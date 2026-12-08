package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.app.scheduling.automation.AutomationAgentSettlement
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.ZoneId

/**
 * The terminal settlement of one agent run against the real file database and a real localhost
 * provider reply. A retryable failure stays inside the same run; only exhaustion owes a receipt.
 */
class S325AutomationAgentSettlementTest {
    /** One attempt left: the 503 is retried in the same run, the exhausted retry owes the receipt. */
    @Test
    fun retryableFailureReusesTheSameRunThenOwesOneReceiptWhenExhausted() = runBlocking {
        val root = Files.createTempDirectory("s325-settle-retry").toFile()
        try {
            // Two independent 503 replies: the first attempt and the single retry of the same run.
            val replies = listOf(
                ProviderReplayReply(503, "application/json", """{"error":"synthetic-upstream-down"}"""),
                ProviderReplayReply(503, "application/json", """{"error":"synthetic-upstream-down"}"""),
            )
            withS323GoalRuntime(root, replies, seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-settle-retry-data").toFile()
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
                    // maxRetries = 1 => maxAttempts = 2: the retry is the last attempt of this run.
                    val created = host.schedules.create(agentDraft(maxRetries = 1))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)

                    // First attempt: the action reports a retryable failure; the run stays the same row.
                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val firstSettlement = AutomationAgentSettlement(store, clock, noticePortOf(host))
                    val firstClaim = requireNotNull(
                        store.claimScheduled(created.id, slot, HOST_OWNER, clock.now(), created.version),
                    )
                    val firstOutcome = host.actors.actions.perform(firstClaim)
                    assertEquals(AutomationRunStatus.ERROR, firstOutcome.status)
                    assertTrue("the first real failure is retryable", firstOutcome.retryable)
                    assertTrue(firstSettlement.finish(firstClaim, firstOutcome))
                    val afterFirst = store.listRuns(created.id).single()
                    assertEquals("the failure is retryable", AutomationRunStatus.RETRYING, afterFirst.status)
                    assertFalse(
                        "an attempt with retries left owes no receipt",
                        "notification_pending" in afterFirst.delivery.markers,
                    )
                    val retryAt = requireNotNull(afterFirst.times.nextAttemptAt)
                    assertEquals("the original backoff is kept", clock.now.plusSeconds(60), retryAt)
                    assertEquals("no receipt wake is registered while retrying", 0, host.shown.size)

                    // Second (final) attempt of the same run, re-claimed exactly like the scheduler owner.
                    clock.now = retryAt
                    val settlement = AutomationAgentSettlement(store, clock, noticePortOf(host))
                    val claim = requireNotNull(
                        store.claimRetry(afterFirst.id, HOST_OWNER, clock.now(), created.version),
                    ) { "the retry must be claimable by the same owner" }
                    assertEquals("the retry is the same run", afterFirst.id, claim.run.id)
                    assertEquals("the retry advanced the attempt", 2, claim.run.attempt.attempt)
                    val outcome = host.actors.actions.perform(claim)
                    assertEquals(AutomationRunStatus.ERROR, outcome.status)
                    assertTrue("the real failure must be retryable", outcome.retryable)
                    assertTrue("the exhausted attempt settles durably", settlement.finish(claim, outcome))

                    val runs = store.listRuns(created.id)
                    assertEquals("still exactly one run", 1, runs.size)
                    val finished = runs.single()
                    assertEquals(afterFirst.id, finished.id)
                    assertEquals("the retry advanced the same run", 2, finished.attempt.attempt)
                    assertEquals(AutomationRunStatus.ERROR, finished.status)
                    assertTrue(
                        "an exhausted failure owes the terminal receipt",
                        "notification_pending" in finished.delivery.markers,
                    )
                    assertFalse("nothing is announced at settlement", "notification" in finished.delivery.markers)
                    assertEquals("exactly two provider requests", 2, fixture.network.requests)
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

    /** A sentinel heartbeat success stays silent: no receipt marker and no OS call. */
    @Test
    fun sentinelHeartbeatStaysSilent() = runBlocking {
        val root = Files.createTempDirectory("s325-settle-heartbeat").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("HEARTBEAT_OK")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-settle-heartbeat-data").toFile()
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
                    val created = host.schedules.create(agentDraft(maxRetries = 1, heartbeat = true))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)

                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val settlement = AutomationAgentSettlement(store, clock, noticePortOf(host))
                    val claim = requireNotNull(store.claimScheduled(created.id, slot, HOST_OWNER, clock.now(), created.version))
                    assertTrue(settlement.finish(claim, host.actors.actions.perform(claim)))

                    val run = store.listRuns(created.id).single()
                    assertEquals(AutomationRunStatus.HEARTBEAT_OK, run.status)
                    assertFalse("notification_pending" in run.delivery.markers)
                    assertFalse("notification" in run.delivery.markers)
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

    @Test
    fun dedicatedHeartbeatProviderFailureStaysSilentWithoutRetries(): Unit = runBlocking {
        val root = Files.createTempDirectory("s325-settle-heartbeat-error").toFile()
        val unavailable = ProviderReplayReply.rejection(503)
        try {
            withS323GoalRuntime(root, listOf(unavailable), seedIfEmpty = false) { fixture, peers ->
                val dataRoot = root.resolve("automation").apply { check(mkdir()) }
                val clock = S325Clock(s325Slot())
                val ownerJob = SupervisorJob()
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    CoroutineScope(ownerJob + Dispatchers.Default),
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(agentDraft(maxRetries = 0, heartbeat = true))
                    assertTrue(host.actors.models.authorizeDefinition(created.id, created.version))
                    val slot = requireNotNull(created.timing.nextRunAt)
                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val claim = requireNotNull(store.claimScheduled(created.id, slot, HOST_OWNER, clock.now(), created.version))
                    val outcome = host.actors.actions.perform(claim)
                    peers.single().captured()
                    assertEquals(AutomationRunStatus.ERROR, outcome.status)
                    assertTrue("the HTTP 503 was retryable before the budget was applied", outcome.retryable)
                    assertTrue(AutomationAgentSettlement(store, clock, noticePortOf(host)).finish(claim, outcome))

                    val run = store.listRuns(created.id).single()
                    assertEquals(claim.run.id, run.id)
                    assertEquals(AutomationRunStatus.ERROR, run.status)
                    assertFalse("notification_pending" in run.delivery.markers)
                    assertFalse("notification" in run.delivery.markers)
                    assertTrue(host.shown.isEmpty())
                    assertEquals(1, fixture.network.requests)
                } finally {
                    ownerJob.cancelAndJoin()
                    host.close()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** A dedicated heartbeat that reports real work gets exactly one direct announcement. */
    @Test
    fun dedicatedHeartbeatWithRealWorkAnnouncesOnceAndNeverQueuesAReceipt() = runBlocking {
        val root = Files.createTempDirectory("s325-settle-heartbeat-work").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("需要复习 3 个题库")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-settle-heartbeat-work-data").toFile()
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
                    val created = host.schedules.create(agentDraft(maxRetries = 1, heartbeat = true))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)

                    val store = SqlAutomationStore({ host.mistakes }, { host.zone })
                    val settlement = AutomationAgentSettlement(store, clock, noticePortOf(host))
                    val claim = requireNotNull(store.claimScheduled(created.id, slot, HOST_OWNER, clock.now(), created.version))
                    assertTrue(settlement.finish(claim, host.actors.actions.perform(claim)))

                    val run = store.listRuns(created.id).single()
                    assertEquals(AutomationRunStatus.SUCCESS, run.status)
                    assertFalse(
                        "a dedicated heartbeat never queues a receipt",
                        "notification_pending" in run.delivery.markers,
                    )
                    assertEquals("exactly one direct announcement", 1, host.shown.size)
                    assertTrue("需要复习" in host.shown.single())
                    assertTrue("notification" in run.delivery.markers)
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
}

/** The agent draft used here: a bounded retry budget so the exhausted attempt is reachable quickly. */
private fun agentDraft(maxRetries: Int, heartbeat: Boolean = false): AutomationDraft = AutomationDraft(
    name = "合成 Agent 结算",
    schedule = AutomationSchedule(AutomationScheduleKind.ONCE, time = "09:05", date = "2026-12-09", timezone = "Asia/Shanghai"),
    prompt = "结算正文",
    enabled = true,
    action = AutomationAction.AGENT_TURN,
    agent = com.deepstudent.features.workflow.api.AutomationAgent(
        prompt = null,
        sessionMode = AutomationSessionMode.NAMED,
        heartbeat = heartbeat,
    ),
    options = AutomationOptions(maxRetries = maxRetries, retryBackoffSeconds = 60),
)

/** The owner the host scheduler uses, so the claim fences line up with the production claimer. */
private const val HOST_OWNER = "main:s325-agent"

/** The production notify channel over this fixture's own recorded sink, like the App wires it. */
private fun noticePortOf(host: S325AutomationHost): com.deepstudent.app.scheduling.automation.AutomationActionPort =
    com.deepstudent.app.scheduling.automation.MainAutomationActions(
        vfs = { host.vfs },
        logger = com.deepstudent.core.common.logging.NoopLogger,
        agentAction = host.actors.actions,
        notification = { fire, dispatch ->
            host.shown += "${fire.scheduleId.value}|${dispatch.title}|${dispatch.body}"
            true
        },
    )
