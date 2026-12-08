package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

class S325AutomationReceiptRecoveryTest {
    @Test
    fun aColdReopenReplansOnlyTheDurableReceiptWithoutModelAuthorization(): Unit = runBlocking {
        val root = Files.createTempDirectory("s325-receipt-recovery").toFile()
        try {
            withTimeout(30_000) {
                withS323GoalRuntime(root, listOf(s323Text("S325_COLD_RECEIPT")), seedIfEmpty = false) { fixture, _ ->
                    val clock = S325Clock(s325Slot())
                    val agent = MainAutomationAgent(fixture.ports.generation)
                    val original = root.resolve("original").apply { check(mkdir()) }
                    val models = s325AutomationModels(original.resolve("models/config.json"))
                    val refusals = AtomicInteger()
                    val completed = withHost(original, clock, models, agent, acceptNotice = {
                        refusals.incrementAndGet()
                        false
                    }) { host ->
                        models.saveConfirmed(s325ModelDraft())
                        val definition = host.schedules.create(s325AgentTurnDraft("Synthetic cold receipt", null))
                        models.authorizeDefinition(definition.id, definition.version)
                        host.schedules.replan(definition.id)
                        val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                        host.schedules.runWorker(host.request(definition.id, slot))
                        val first = host.wakeups.enqueued.distinct().single { (key, _) -> key.value.startsWith(RECEIPT_PREFIX) }
                        assertEquals(0, refusals.get())
                        host.schedules.runWorker(request(first.first, first.second))
                        host.schedules.runWorker(request(first.first, first.second))
                        assertEquals("the old wake must not try the channel again", 1, refusals.get())
                        val originalRun = host.schedules.listRuns(definition.id).single()
                        assertEquals(AutomationRunStatus.SUCCESS, originalRun.status)
                        assertEquals(listOf("notification_pending"), originalRun.delivery.markers)
                        val retryAt = clock.now.plusSeconds(300)
                        assertEquals(retryAt, originalRun.times.nextAttemptAt)
                        assertTrue((first.first to retryAt) in host.wakeups.enqueued)
                        ReopenEvidence(definition.id, originalRun.id, first.first, first.second, retryAt)
                    }
                    val cold = root.resolve("cold").apply { check(mkdir()) }
                    original.resolve("mistakes.db").copyTo(cold.resolve("mistakes.db"))
                    val coldModels = s325AutomationModels(cold.resolve("models/config.json"))
                    assertNull(coldModels.current())
                    clock.now = completed.retryAt.minusMillis(1)
                    withHost(cold, clock, coldModels, agent) { reopened ->
                        reopened.schedules.replanAll()
                        assertEquals(listOf(completed.receiptId to completed.retryAt), reopened.wakeups.enqueued.distinct())
                        val retry = request(completed.receiptId, completed.retryAt)
                        reopened.schedules.runWorker(retry)
                        assertTrue("cannot deliver before the durable retry time", reopened.shown.isEmpty())
                        clock.now = completed.retryAt
                        reopened.schedules.runWorker(request(completed.receiptId, completed.firstAt))
                        assertTrue("the old token must remain stale", reopened.shown.isEmpty())
                        reopened.schedules.runWorker(retry)
                        reopened.schedules.runWorker(retry)
                        val delivered = reopened.schedules.listRuns(completed.automationId).single()
                        assertEquals(completed.runId, delivered.id)
                        assertEquals(AutomationRunStatus.SUCCESS, delivered.status)
                        assertFalse(reopened.schedules.list().single().draft.enabled)
                        assertEquals(listOf("notification"), delivered.delivery.markers)
                        assertNull(delivered.times.nextAttemptAt)
                        assertEquals(1, reopened.shown.size)
                        assertEquals("the recovered receipt must not generate another chat turn", 1, fixture.network.requests)
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun <T> withHost(
        root: java.io.File,
        clock: S325Clock,
        models: MainAutomationModels,
        agent: MainAutomationAgent,
        acceptNotice: () -> Boolean = { true },
        block: suspend (S325AutomationHost) -> T,
    ): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val host = S325AutomationHost(root, clock, ZoneId.of("Asia/Shanghai"), models, agent, scope, notificationAccepted = acceptNotice)
        return try {
            block(host)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            host.close()
        }
    }

    private fun request(id: ScheduleId, at: Instant) = ScheduledWorkRequest(id, OccurrenceNo.positive(at.toEpochMilli()))

    private data class ReopenEvidence(
        val automationId: String,
        val runId: String,
        val receiptId: ScheduleId,
        val firstAt: Instant,
        val retryAt: Instant,
    )

    private companion object {
        const val RECEIPT_PREFIX = "a325.receipt."
    }
}
