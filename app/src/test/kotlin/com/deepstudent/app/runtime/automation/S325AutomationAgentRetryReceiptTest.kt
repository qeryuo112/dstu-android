package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.ZoneId

class S325AutomationAgentRetryReceiptTest {
    @Test
    fun realProviderFailureRetriesTheSameRunAndOnlyTerminalFailureOwesANotice(): Unit = runBlocking {
        val root = Files.createTempDirectory("s325-failed-agent-receipt").toFile()
        val reply = ProviderReplayReply(503, "application/json", """{"error":{"message":"synthetic failure"}}""")
        try {
            withTimeout(30_000) {
                withS323GoalRuntime(root, listOf(reply, reply), seedIfEmpty = false) { fixture, _ ->
                    val clock = S325Clock(s325Slot())
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val storeRoot = root.resolve("automation").apply { check(mkdir()) }
                    val models = s325AutomationModels(storeRoot.resolve("models/config.json"))
                    val host = S325AutomationHost(
                        storeRoot,
                        clock,
                        ZoneId.of("Asia/Shanghai"),
                        models,
                        MainAutomationAgent(fixture.ports.generation),
                        scope,
                    )
                    try {
                        models.saveConfirmed(s325ModelDraft())
                        val draft = s325AgentTurnDraft("Synthetic failed run", null).copy(
                            options = AutomationOptions(maxRetries = 1, retryBackoffSeconds = 60),
                        )
                        val definition = host.schedules.create(draft)
                        models.authorizeDefinition(definition.id, definition.version)
                        host.schedules.replan(definition.id)
                        val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                        host.schedules.runWorker(host.request(definition.id, slot))
                        assertEquals(1, fixture.network.requests)
                        val first = host.schedules.listRuns(definition.id).single()
                        assertEquals(
                            "a real recoverable failure should keep the first run retrying",
                            AutomationRunStatus.RETRYING,
                            first.status,
                        )
                        assertEquals(1, first.attempt.attempt)
                        assertTrue(first.delivery.markers.isEmpty())
                        assertTrue(host.wakeups.enqueued.none { (id, _) -> id.value.startsWith("a325.receipt.") })

                        val retryAt = clock.now.plusSeconds(60)
                        assertEquals(retryAt, first.times.nextAttemptAt)
                        assertTrue(host.schedules.scheduleId(definition.id) to retryAt in host.wakeups.enqueued)
                        clock.now = retryAt
                        host.schedules.runWorker(host.request(definition.id, retryAt))
                        val terminal = host.schedules.listRuns(definition.id).single()
                        assertEquals(first.id, terminal.id)
                        assertEquals(2, terminal.attempt.attempt)
                        assertEquals(AutomationRunStatus.ERROR, terminal.status)
                        assertEquals(listOf("notification_pending"), terminal.delivery.markers)
                        assertEquals(2, fixture.network.requests)
                        val (key, noticeAt) = host.wakeups.enqueued.distinct().single { (id, _) -> id.value.startsWith("a325.receipt.") }
                        val notice = ScheduledWorkRequest(key, OccurrenceNo.positive(noticeAt.toEpochMilli()))
                        host.schedules.runWorker(notice)
                        host.schedules.runWorker(notice)
                        val delivered = host.schedules.listRuns(definition.id).single()
                        assertEquals(first.id, delivered.id)
                        assertEquals(AutomationRunStatus.ERROR, delivered.status)
                        assertEquals(listOf("notification"), delivered.delivery.markers)
                        assertNull(delivered.times.nextAttemptAt)
                        assertEquals(1, host.shown.size)
                        assertEquals(2, fixture.network.requests)
                    } finally {
                        scope.coroutineContext[Job]?.cancelAndJoin()
                        host.close()
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
