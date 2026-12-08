package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.app.scheduling.automation.AutomationActionPort
import com.deepstudent.app.scheduling.automation.AutomationNotices
import com.deepstudent.app.scheduling.automation.MainAutomationActions
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

/**
 * Terminal receipts for the shared agent turn. A run that really completed owes exactly one
 * notification; silence is reserved for a heartbeat that reported `HEARTBEAT_OK`.
 */
class S325AutomationAgentNoticeTest {
    @Test
    fun successLeavesAPendingReceiptThatADeliverySettlesOnce() = runBlocking {
        val root = Files.createTempDirectory("s325-agent-notice").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("通知正文")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-agent-notice-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("通知定义", null))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)

                    host.schedules.runWorker(host.request(created.id, slot))
                    val settled = host.schedules.listRuns(created.id).single()
                    assertEquals(AutomationRunStatus.SUCCESS, settled.status)
                    assertTrue("the terminal receipt is durable before any OS delivery", "notification_pending" in settled.delivery.markers)
                    assertFalse("settling the run must not by itself show an OS notification", "notification" in settled.delivery.markers)
                    assertEquals("no notification is sent during settlement", 0, host.shown.size)

                    // One real delivery settles the receipt and never re-runs the agent.
                    assertEquals(1, host.schedules.deliverPendingNotifications())
                    assertEquals(1, host.shown.size)
                    val delivered = host.schedules.listRuns(created.id).single()
                    assertTrue("notification" in delivered.delivery.markers)
                    assertFalse("notification_pending" in delivered.delivery.markers)

                    // Repeating delivery finds no pending receipt and adds no second notification.
                    assertEquals(0, host.schedules.deliverPendingNotifications())
                    assertEquals(1, host.shown.size)
                    assertEquals("delivery never calls the chat", 1, fixture.network.requests)
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun refusedNotificationKeepsTheReceiptPendingAcrossReopen() = runBlocking {
        val root = Files.createTempDirectory("s325-agent-notice-refused").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("拒绝后重投")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-agent-notice-refused-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val modelsFile = dataRoot.resolve("automation-models/slot.json")
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(modelsFile),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                    notificationAccepted = { false },
                )
                val created = try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val definition = host.schedules.create(s325AgentTurnDraft("权限被拒定义", null))
                    host.actors.models.authorizeDefinition(definition.id, definition.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    host.schedules.runWorker(host.request(definition.id, slot))
                    val settled = host.schedules.listRuns(definition.id).single()
                    assertEquals(AutomationRunStatus.SUCCESS, settled.status)
                    assertTrue("notification_pending" in settled.delivery.markers)

                    // The receipt is not yet due: a fresh refusal schedules the frozen 5-minute retry.
                    assertEquals("a refused channel delivers nothing", 0, host.schedules.deliverPendingNotifications())
                    assertEquals(0, host.shown.size)
                    val stillPending = host.schedules.listRuns(definition.id).single()
                    assertFalse("a refusal must not fake a marker", "notification" in stillPending.delivery.markers)
                    assertTrue("notification_pending" in stillPending.delivery.markers)
                    val retryAt = requireNotNull(stillPending.times.nextAttemptAt)
                    assertEquals(clock.now, retryAt.minusSeconds(300))
                    definition
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                }

                // Reopen from the durable bytes in a new directory after the retry instant: the receipt
                // survives the cold start and only the original run is delivered.
                clock.now = clock.now.plusSeconds(301)
                val reopenedRoot = Files.createTempDirectory("s325-agent-notice-refused-cold").toFile()
                java.nio.file.Files.copy(dataRoot.resolve("mistakes.db").toPath(), reopenedRoot.resolve("mistakes.db").toPath())
                val reopenedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val reopened = S325AutomationHost(
                    reopenedRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(reopenedRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    reopenedScope,
                )
                try {
                    // The cold copy carries the allowance bytes too, so the same run is the only subject.
                    assertEquals("a pending receipt is owed after reopen", 1, reopened.schedules.deliverPendingNotifications())
                    assertEquals(1, reopened.shown.size)
                    val run = reopened.schedules.listRuns(created.id).single()
                    assertTrue("notification" in run.delivery.markers)
                    assertEquals("the agent did not run twice", 1, fixture.network.requests)
                } finally {
                    reopenedScope.coroutineContext[Job]?.cancelAndJoin()
                    reopened.close()
                    reopened.deleteRoot()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun heartbeatSuccessStaysSilentWithNoReceiptAtAll() = runBlocking {
        val root = Files.createTempDirectory("s325-agent-heartbeat").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("HEARTBEAT_OK")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-agent-heartbeat-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("心跳定义", null, heartbeat = true))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)

                    host.schedules.runWorker(host.request(created.id, slot))
                    val run = host.schedules.listRuns(created.id).single()
                    assertEquals(AutomationRunStatus.HEARTBEAT_OK, run.status)
                    assertFalse("a silent heartbeat owes no receipt", "notification_pending" in run.delivery.markers)
                    assertFalse("notification" in run.delivery.markers)
                    assertEquals(0, host.schedules.deliverPendingNotifications())
                    assertEquals(0, host.shown.size)
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------------------------------------------------------------- A4a: receipt plan/run + key mapping

    @Test
    fun receiptKeyIsTheExecutionKeyInItsOwnDomain() {
        val execution = ScheduleId.parse("a325." + "b".repeat(64))
        val receipt = AutomationNotices.receiptId(execution)
        assertEquals("a325.receipt." + "b".repeat(64), receipt.value)
        assertEquals(execution, AutomationNotices.executionId(receipt))

        // Other domains, the receipt domain itself and a forged hash are all rejected.
        assertNull(AutomationNotices.executionId(ScheduleId.parse("a325." + "b".repeat(64))))
        assertNull(AutomationNotices.executionId(ScheduleId.parse("w325." + "b".repeat(64))))
        assertNull(AutomationNotices.executionId(ScheduleId.parse("a325.receipt.")))
        assertEquals(
            false,
            runCatching { AutomationNotices.receiptId(ScheduleId.parse("a325.receipt." + "b".repeat(64))) }.isSuccess,
        )
        assertEquals(false, runCatching { AutomationNotices.receiptId(ScheduleId.parse("w325.abc")) }.isSuccess)
    }

    /** A receipt that was already delivered once only clears its stale pending marker; no second OS call. */
    @Test
    fun alreadyDeliveredReceiptOnlyClearsThePendingMarker() = runBlocking {
        val root = Files.createTempDirectory("s325-receipt-delivered").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("已投递")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-receipt-delivered-data").toFile()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    S325Clock(s325Slot()),
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("已投递定义", null))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    host.schedules.runWorker(host.request(created.id, slot))

                    val run = host.schedules.listRuns(created.id).single()
                    // Simulate a crash between the OS call and the receipt write: both markers exist.
                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    store.markDelivery(run, "notification", present = true, alsoClear = null)
                    assertTrue("notification" in store.listRuns(created.id).single().delivery.markers)
                    assertTrue("notification_pending" in store.listRuns(created.id).single().delivery.markers)

                    val execution = host.schedules.scheduleId(created.id)
                    val notices = AutomationNotices(store, host.actors.actions, host.clock)
                    val outcome = notices.run(created.id, OccurrenceNo.positive(slot.toEpochMilli()))
                    assertEquals(ScheduledWorkOutcome.Done, outcome)
                    assertEquals("no second OS notification", 0, host.shown.size)
                    val cleared = store.listRuns(created.id).single()
                    assertTrue("notification" in cleared.delivery.markers)
                    assertFalse("notification_pending" in cleared.delivery.markers)
                    assertNull("the retry instant is cleared with the pending marker", cleared.times.nextAttemptAt)
                    assertEquals(1, fixture.network.requests)

                    // The execution key itself is not a receipt key.
                    assertNull(AutomationNotices.executionId(execution))
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** plan registers the exact receipt instant; run ignores early or foreign tokens and retries until due. */
    @Test
    fun planRegistersTheExactReceiptInstantAndRunHonoursItsToken() = runBlocking {
        val root = Files.createTempDirectory("s325-receipt-plan").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("回执计划")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-receipt-plan-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val hostAccepted = java.util.concurrent.atomic.AtomicBoolean(true)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                    notificationAccepted = { hostAccepted.get() },
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("计划定义", null))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    host.schedules.runWorker(host.request(created.id, slot))

                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val execution = host.schedules.scheduleId(created.id)
                    val wake = RecordingWakeups()
                    // The production notify channel: the same sink the fixture wires, with a switchable refusal.
                    val noticeActions = MainAutomationActions(
                        vfs = { host.vfs },
                        logger = NoopLogger,
                        agentAction = host.actors.actions,
                        notification = { fire, dispatch ->
                            if (hostAccepted.get()) {
                                host.shown += "${fire.scheduleId.value}|${dispatch.title}|${dispatch.body}"
                                true
                            } else {
                                false
                            }
                        },
                    )
                    val notices = AutomationNotices(store, noticeActions, clock)

                    // Refuse the first delivery: the receipt keeps pending and moves +5 minutes from now.
                    hostAccepted.set(false)
                    notices.plan(created.id, execution, wake)
                    val planned = wake.enqueued.single()
                    assertEquals(AutomationNotices.receiptId(execution), planned.first)
                    assertEquals(s325Slot(), planned.second)

                    // An early token is not due; nothing is delivered for it.
                    assertEquals(
                        ScheduledWorkOutcome.Done,
                        notices.run(created.id, OccurrenceNo.positive(s325Slot().toEpochMilli() - 1)),
                    )
                    assertEquals(0, host.shown.size)

                    // Due at the planned instant: the refused channel writes the frozen retry and no marker.
                    assertEquals(
                        ScheduledWorkOutcome.Done,
                        notices.run(created.id, OccurrenceNo.positive(s325Slot().toEpochMilli())),
                    )
                    assertEquals(0, host.shown.size)
                    val pending = store.listRuns(created.id).single()
                    assertTrue("notification_pending" in pending.delivery.markers)
                    assertFalse("notification" in pending.delivery.markers)
                    val retryAt = requireNotNull(pending.times.nextAttemptAt)
                    assertEquals(clock.now, retryAt.minusSeconds(300))

                    // After the retry instant the plan moves, and a real delivery clears the receipt.
                    clock.now = retryAt
                    notices.plan(created.id, execution, wake)
                    assertEquals(retryAt, wake.enqueued.last().second)
                    hostAccepted.set(true)
                    assertEquals(
                        ScheduledWorkOutcome.Done,
                        notices.run(created.id, OccurrenceNo.positive(retryAt.toEpochMilli())),
                    )
                    assertEquals(1, host.shown.size)
                    val delivered = store.listRuns(created.id).single()
                    assertTrue("notification" in delivered.delivery.markers)
                    assertFalse("notification_pending" in delivered.delivery.markers)
                    assertEquals("the chat ran exactly once", 1, fixture.network.requests)
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** A throwing channel is not a delivery: the receipt stays pending and a later pass can still deliver. */
    @Test
    fun throwingChannelKeepsTheReceiptAndALaterPassDelivers() = runBlocking {
        val root = Files.createTempDirectory("s325-receipt-throw").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("异常后补投")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-receipt-throw-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                var fail = true
                val actions = object : AutomationActionPort {
                    override suspend fun perform(claim: com.deepstudent.features.workflow.api.AutomationClaim) =
                        error("the action port is not used by receipts")

                    override suspend fun notifyTerminal(runId: String, title: String, body: String): Boolean {
                        if (fail) error("channel down")
                        return true
                    }
                }
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("异常定义", null))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    host.schedules.runWorker(host.request(created.id, slot))

                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val notices = AutomationNotices(store, actions, clock)
                    assertEquals(0, notices.deliverPending())
                    val pending = store.listRuns(created.id).single()
                    assertTrue("notification_pending" in pending.delivery.markers)
                    assertFalse("a throw must not fake a delivery", "notification" in pending.delivery.markers)
                    val retryAt = requireNotNull(pending.times.nextAttemptAt)
                    assertEquals(clock.now, retryAt.minusSeconds(300))

                    // Once the channel recovers the same receipt is delivered exactly once.
                    fail = false
                    clock.now = retryAt
                    assertEquals(1, notices.deliverPending())
                    val delivered = store.listRuns(created.id).single()
                    assertTrue("notification" in delivered.delivery.markers)
                    assertFalse("notification_pending" in delivered.delivery.markers)
                    assertEquals(0, notices.deliverPending())
                    assertEquals(1, fixture.network.requests)
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    // ------------------------------------------------- A4a 回修：精确 token、历史回执、窄 regex

    /** A token one millisecond beyond the real due instant must not deliver anything. */
    @Test
    fun aFutureTokenBeyondTheCeiledInstantDeliversNothing() = runBlocking {
        val root = Files.createTempDirectory("s325-token-future").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("未来令牌")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-token-future-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("未来令牌定义", null))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    host.schedules.runWorker(host.request(created.id, slot))

                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val notices = AutomationNotices(store, host.noticePort(), clock)
                    // The clock is already due, so only the token itself can block the delivery.
                    assertEquals(
                        ScheduledWorkOutcome.Done,
                        notices.run(created.id, OccurrenceNo.positive(slot.toEpochMilli() + 1)),
                    )
                    assertEquals("a foreign future token must not call the OS", 0, host.shown.size)
                    val run = store.listRuns(created.id).single()
                    assertTrue("notification_pending" in run.delivery.markers)
                    assertFalse("notification" in run.delivery.markers)
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** A sub-millisecond finish instant is ceiled: the planned token is the same one `run` accepts. */
    @Test
    fun subMillisecondFinishIsCeiledAndItsExactTokenDelivers() = runBlocking {
        val root = Files.createTempDirectory("s325-token-ceil").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("毫秒上行")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-token-ceil-data").toFile()
                // The finish instant carries a fraction of a millisecond.
                val finish = s325Slot().plusNanos(123_000)
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("毫秒定义", null))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    clock.now = finish
                    host.schedules.runWorker(host.request(created.id, slot))

                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val actual = requireNotNull(store.nextPendingNotificationAt(created.id))
                    assertTrue("the fixture must really carry a sub-millisecond instant", actual.nano != 0)

                    val execution = host.schedules.scheduleId(created.id)
                    val wake = RecordingWakeups()
                    val notices = AutomationNotices(store, host.noticePort(), clock)
                    notices.plan(created.id, execution, wake)
                    val registered = wake.enqueued.single().second
                    val token = registered.toEpochMilli()
                    // The token is the ceiling, and the registration keeps the exact millisecond instant.
                    assertEquals(actual.toEpochMilli() + 1, token)
                    assertEquals(Instant.ofEpochMilli(token), registered)

                    // A legal token that woke slightly early must not touch the receipt, and asks the
                    // platform to keep the same token rather than re-registering it from inside the run.
                    clock.now = Instant.ofEpochMilli(token).minusMillis(1)
                    assertEquals(
                        ScheduledWorkOutcome.Retry,
                        notices.run(created.id, OccurrenceNo.positive(token)),
                    )
                    assertEquals(0, host.shown.size)
                    assertTrue("notification_pending" in store.listRuns(created.id).single().delivery.markers)

                    // At the exact instant the same token delivers once; nothing is left due, so no Retry.
                    clock.now = Instant.ofEpochMilli(token)
                    assertEquals(
                        ScheduledWorkOutcome.Done,
                        notices.run(created.id, OccurrenceNo.positive(token)),
                    )
                    assertEquals(1, host.shown.size)
                    val delivered = store.listRuns(created.id).single()
                    assertTrue("notification" in delivered.delivery.markers)
                    assertFalse("notification_pending" in delivered.delivery.markers)
                    assertEquals(1, fixture.network.requests)
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** A historical receipt of a completed turn survives the definition's later action change. */
    @Test
    fun historicalReceiptSurvivesALaterActionChange() = runBlocking {
        val root = Files.createTempDirectory("s325-receipt-history").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("历史回执")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-receipt-history-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("历史定义", null))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    host.schedules.runWorker(host.request(created.id, slot))

                    // The definition is re-enabled for a notify action after the agent turn finished.
                    val notifyDraft = com.deepstudent.features.workflow.api.AutomationDraft(
                        name = "历史定义",
                        schedule = com.deepstudent.features.workflow.api.AutomationSchedule(
                            com.deepstudent.features.workflow.api.AutomationScheduleKind.ONCE,
                            time = "09:05",
                            date = "2026-12-09",
                            timezone = "Asia/Shanghai",
                        ),
                        prompt = "改为提醒",
                        // ONCE already ran and disabled itself; the update keeps that state and stays real.
                        enabled = host.schedules.list().single().draft.enabled,
                        action = com.deepstudent.features.workflow.api.AutomationAction.NOTIFY,
                    )
                    host.schedules.update(created.id, created.version, notifyDraft)
                    assertEquals(
                        com.deepstudent.features.workflow.api.AutomationAction.NOTIFY,
                        host.schedules.list().single().draft.action,
                    )

                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val notices = AutomationNotices(store, host.noticePort(), clock)
                    assertEquals(1, notices.deliverPending())
                    assertEquals("the old receipt still produces one notification", 1, host.shown.size)
                    val run = store.listRuns(created.id).single()
                    assertTrue("notification" in run.delivery.markers)
                    assertFalse("notification_pending" in run.delivery.markers)
                    assertNull("the retry instant is cleared", run.times.nextAttemptAt)
                    assertEquals("the action change never starts a second turn", 1, fixture.network.requests)
                    assertEquals(0, notices.deliverPending())
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                    host.close()
                    host.deleteRoot()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** Key parsing is hash-shaped, not merely prefix-shaped. */
    @Test
    fun keyMappingRejectsPlainSuffixesAndOtherDomains() {
        val valid = "ab".repeat(32)
        val execution = ScheduleId.parse("a325.$valid")
        val receipt = ScheduleId.parse("a325.receipt.$valid")
        assertEquals(receipt, AutomationNotices.receiptId(execution))
        assertEquals(execution, AutomationNotices.executionId(receipt))

        // Plain suffixes, wrong length/case, empty and other domains are all refused.
        listOf(
            "a325.receipt.plain",
            "a325.receipt." + "AB".repeat(32),
            "a325.receipt." + "ab".repeat(31),
            "a325.receipt.",
            "a325.receipt",
            "w325.receipt.$valid",
            "a325.$valid",
        ).forEach { raw ->
            assertNull("must reject $raw", AutomationNotices.executionId(ScheduleId.parseOrNull(raw) ?: return@forEach))
        }
        listOf("a325.plain", "a325." + "AB".repeat(32), "a325.receipt.$valid", "w325.$valid").forEach { raw ->
            assertEquals(
                "must refuse receiptId($raw)",
                false,
                runCatching { AutomationNotices.receiptId(ScheduleId.parse(raw)) }.isSuccess,
            )
        }
    }
}

/**
 * The production notify port over this fixture's own recorded sink. The fixture keeps its channel
 * private, so the A4a cases build exactly the same `MainAutomationActions` shape here.
 */
private fun S325AutomationHost.noticePort(): AutomationActionPort = MainAutomationActions(
    vfs = { vfs },
    logger = NoopLogger,
    agentAction = actors.actions,
    notification = { fire, dispatch ->
        shown += "${fire.scheduleId.value}|${dispatch.title}|${dispatch.body}"
        true
    },
)
