package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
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

class S325AutomationReceiptWorkerTest {
    @Test
    fun settledRunRegistersAReceiptWakeThatNeverRerunsTheAgent(): Unit = runBlocking {
        val root = Files.createTempDirectory("s325-receipt-worker").toFile()
        try {
            withTimeout(30_000) {
                withS323GoalRuntime(root, listOf(s323Text("S325_DURABLE_NOTICE")), seedIfEmpty = false) { fixture, _ ->
                    val clock = S325Clock(s325Slot())
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val storeRoot = root.resolve("automation").apply { check(mkdir()) }
                    val models = s325AutomationModels(storeRoot.resolve("models/config.json"))
                    val host =
                        S325AutomationHost(
                            storeRoot,
                            clock,
                            ZoneId.of("Asia/Shanghai"),
                            models,
                            MainAutomationAgent(fixture.ports.generation),
                            scope,
                        )
                    try {
                        models.saveConfirmed(s325ModelDraft())
                        val definition = host.schedules.create(s325AgentTurnDraft("Synthetic receipt", null))
                        models.authorizeDefinition(definition.id, definition.version)
                        host.schedules.replan(definition.id)
                        val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                        host.schedules.runWorker(host.request(definition.id, slot))

                        val settled = host.schedules.listRuns(definition.id).single()
                        assertEquals(AutomationRunStatus.SUCCESS, settled.status)
                        assertEquals("S325_DURABLE_NOTICE", settled.delivery.summary)
                        assertEquals(listOf("notification_pending"), settled.delivery.markers)
                        assertEquals(1, fixture.network.requests)
                        assertTrue("no receipt should be shown by the execution wake", host.shown.isEmpty())
                        val notices = host.wakeups.enqueued.filter { (id, _) -> id.value.startsWith("a325.receipt.") }.distinct()
                        assertEquals("finished run must register a receipt wake via production replan", 1, notices.size)
                        val (id, at) = notices.single()
                        val receipt = ScheduledWorkRequest(id, OccurrenceNo.positive(at.toEpochMilli()))
                        host.schedules.runWorker(receipt)
                        host.schedules.runWorker(receipt)

                        val delivered = host.schedules.listRuns(definition.id).single()
                        assertEquals(settled.id, delivered.id)
                        assertEquals(listOf("notification"), delivered.delivery.markers)
                        assertNull(delivered.times.nextAttemptAt)
                        assertEquals(1, host.shown.size)
                        assertEquals("receipt wake must not re-run the Agent", 1, fixture.network.requests)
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
