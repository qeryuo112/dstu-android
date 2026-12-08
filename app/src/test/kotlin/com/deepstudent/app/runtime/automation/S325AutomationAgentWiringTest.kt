package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

internal fun s325AgentTurnDraft(
    prompt: String,
    agentPrompt: String?,
    sessionMode: AutomationSessionMode = AutomationSessionMode.NAMED,
    heartbeat: Boolean = false,
    enabled: Boolean = true,
): AutomationDraft = AutomationDraft(
    name = "合成 Agent 计划",
    schedule = AutomationSchedule(AutomationScheduleKind.ONCE, time = "09:05", date = "2026-12-09", timezone = "Asia/Shanghai"),
    prompt = prompt,
    enabled = enabled,
    action = AutomationAction.AGENT_TURN,
    agent = com.deepstudent.features.workflow.api.AutomationAgent(
        prompt = agentPrompt,
        sessionMode = sessionMode,
        heartbeat = heartbeat,
    ),
)

/** 2026-12-09 09:05 Asia/Shanghai, the ONCE slot of [s325AgentTurnDraft]. */
internal fun s325Slot(): Instant = Instant.parse("2026-12-09T01:05:00Z")

class S325AutomationAgentWiringTest {
    /**
     * A definition version the device never allowed must be fenced before the durable claim, even when
     * the scheduled slot is exactly due: no provider request, no run, no slot/wake consumption.
     */
    @Test
    fun unallowedDefinitionIsFencedBeforeTheDurableClaimEvenWhenDue() = runBlocking {
        val root = Files.createTempDirectory("s325-agent-unallowed").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("不应被请求")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-agent-unallowed-data").toFile()
                // The clock is at the persisted slot: lateness no longer hides the admission gap.
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    java.time.ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val definition = host.schedules.create(s325AgentTurnDraft("共享定义正文", "旧记忆正文"))
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    assertEquals(s325Slot(), slot)
                    val requestsBefore = fixture.network.requests
                    // From creation on, an agent version nobody allowed must never register a wake.
                    val wakesBefore = host.wakeups.enqueued.toSet()

                    host.schedules.runWorker(host.request(definition.id, slot))

                    assertEquals("no provider request", requestsBefore, fixture.network.requests)
                    assertEquals("no run may be claimed for an unallowed version", 0, host.schedules.listRuns(definition.id).size)
                    val after = host.schedules.list().single()
                    assertEquals("the unallowed attempt must not consume the slot", slot, after.timing.nextRunAt)
                    assertNull("the unallowed attempt must not record a run time", after.timing.lastRunAt)
                    assertTrue(
                        "creation of an unallowed agent version registers no wake",
                        wakesBefore.isEmpty(),
                    )
                    assertEquals(
                        "replanning may re-register the same slot, never a new eligible wake",
                        wakesBefore,
                        host.wakeups.enqueued.toSet(),
                    )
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

    /** Editing the definition revokes the previous version's allowance; the due slot is not claimed at all. */
    @Test
    fun staleGrantIsFencedBeforeTheDurableClaimWhenDue() = runBlocking {
        val root = Files.createTempDirectory("s325-agent-stale").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("不应被请求")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-agent-stale-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    java.time.ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("原正文", null))
                    // An allowed version registers its real wake; that registered work is what an edit revokes.
                    assertTrue(host.actors.models.authorizeDefinition(created.id, created.version))
                    host.schedules.replan(created.id)
                    val wakesBeforeEdit = host.wakeups.enqueued.toSet()
                    val oldSlot = requireNotNull(created.timing.nextRunAt)
                    val oldRequest = host.request(created.id, oldSlot)
                    assertTrue("the allowed version registers its execution wake", oldRequest.scheduleId to oldSlot in wakesBeforeEdit)
                    val cancellationsBeforeEdit = host.wakeups.cancelled.size

                    val edited = host.schedules.update(
                        created.id,
                        created.version,
                        s325AgentTurnDraft("编辑后的正文", null),
                    )
                    assertNotEquals(created.version, edited.version)
                    assertEquals(
                        "editing only cancels this definition's old execution key, not any other key",
                        listOf(oldRequest.scheduleId),
                        host.wakeups.cancelled.drop(cancellationsBeforeEdit),
                    )
                    val wakesAfterEdit = host.wakeups.enqueued.toSet()
                    assertEquals("an edited version must not add an eligible wake", wakesBeforeEdit, wakesAfterEdit)
                    val slot = requireNotNull(edited.timing.nextRunAt)
                    assertEquals("a prompt edit keeps the due slot", oldSlot, slot)
                    assertEquals("the revoked execution token is actually due", oldSlot, clock.now)
                    val requests = fixture.network.requests
                    assertEquals(0, requests)
                    val wakesBefore = wakesAfterEdit

                    host.schedules.runWorker(oldRequest)

                    assertEquals("the old allowance must not authorize the edited version", requests, fixture.network.requests)
                    assertEquals("no run may be claimed for the edited version", 0, host.schedules.listRuns(created.id).size)
                    val after = host.schedules.list().single()
                    assertEquals(slot, after.timing.nextRunAt)
                    assertNull(after.timing.lastRunAt)
                    assertEquals(
                        "replanning may re-register the same slot, never a new eligible wake",
                        wakesBefore,
                        host.wakeups.enqueued.toSet(),
                    )
                    // A manual replay of the old token is the same refusal: no request, no run, no slot use.
                    host.schedules.runWorker(oldRequest)
                    assertEquals(requests, fixture.network.requests)
                    assertEquals(0, host.schedules.listRuns(created.id).size)
                    assertEquals(slot, host.schedules.list().single().timing.nextRunAt)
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

    /** A manual run without an allowance returns the explicit non-retryable refusal and writes no row. */
    @Test
    fun manualRunWithoutAllowanceRefusesBeforeAnyClaim() = runBlocking {
        val root = Files.createTempDirectory("s325-agent-manual").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("不应被请求")), seedIfEmpty = false) { fixture, _ ->
                val dataRoot = Files.createTempDirectory("s325-agent-manual-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    java.time.ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("手动正文", null))
                    val requests = fixture.network.requests

                    val failure = runCatching { host.schedules.runNow(created.id, created.version) }.exceptionOrNull()

                    val dstu = failure as? DstuException
                    assertEquals(AGENT_MODEL_REQUIRED, dstu?.error?.code)
                    assertEquals("no request may leave the device", requests, fixture.network.requests)
                    assertEquals("no run row may be written", 0, host.schedules.listRuns(created.id).size)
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
    fun allowedNamedOnceTurnGeneratesOnceThroughRealBrokerAndSettlesDurably() = runBlocking {
        val root = Files.createTempDirectory("s325-agent-named").toFile()
        val marker = "S325-NAMED-ONCE-MARKER"
        val replies = listOf(
            com.deepstudent.app.runtime.goal.s323Tool("builtin-script_add", """{"a":2,"b":3}"""),
            s323Text(marker),
        )
        try {
            withS323GoalRuntime(root, replies, seedIfEmpty = false) { fixture, peers ->
                val dataRoot = Files.createTempDirectory("s325-agent-named-data").toFile()
                val clock = S325Clock(s325Slot())
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val host = S325AutomationHost(
                    dataRoot,
                    clock,
                    java.time.ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    scope,
                )
                try {
                    host.actors.models.saveConfirmed(s325ModelDraft())
                    val created = host.schedules.create(s325AgentTurnDraft("共享定义正文", "生效 Agent 正文"))
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    val slot = requireNotNull(host.schedules.list().single().timing.nextRunAt)
                    assertEquals(s325Slot(), slot)

                    // The real Broker ticket must be approved by the host before the turn can finish.
                    val tickets = java.util.concurrent.CopyOnWriteArrayList<String>()
                    val approvals = launch {
                        fixture.broker.pending().collect { pending ->
                            if (pending.isEmpty()) return@collect
                            val ticket = pending.single()
                            tickets += ticket.address.id.value
                            assertTrue(fixture.broker.decide(ticket.address, allow = true))
                        }
                    }
                    try {
                        host.schedules.runWorker(host.request(created.id, slot))
                    } finally {
                        approvals.cancelAndJoin()
                    }
                    assertEquals("one real tool approval", 1, tickets.size)
                    assertEquals("tool round plus final answer", 2, fixture.network.requests)
                    val body = peers.first().captured().body
                    assertTrue("the effective prompt is the agent prompt", body.contains("生效 Agent 正文"))
                    assertTrue("imported sessions are never reused", !body.contains("真实用户请求"))

                    val definition = host.schedules.list().single()
                    assertEquals("the ONCE slot completes and disables itself", false, definition.draft.enabled)
                    val runs = host.schedules.listRuns(created.id)
                    val run = runs.single()
                    assertEquals(1, runs.count { it.status == AutomationRunStatus.SUCCESS })
                    assertEquals(AutomationRunStatus.SUCCESS, run.status)
                    val sessionId = requireNotNull(run.delivery.sessionId)
                    assertTrue(sessionId.startsWith(AutomationSessions.PREFIX))
                    assertEquals(marker, run.delivery.summary)
                    assertEquals(null, run.delivery.error)
                    assertTrue("a normal success owes a terminal receipt", "notification_pending" in run.delivery.markers)
                    assertEquals(
                        "a named success writes its own session id onto the live version",
                        sessionId,
                        definition.agentSessionId,
                    )
                    assertTrue(
                        "the agent task is durable in the chat database",
                        durableAssistant(fixture.chat, run.delivery.sessionId!!) == 1L,
                    )

                    // A repeated wake with the same token finds no live slot and adds nothing.
                    val before = host.schedules.listRuns(created.id).size
                    host.schedules.runWorker(host.request(created.id, slot))
                    assertEquals(before, host.schedules.listRuns(created.id).size)
                    assertEquals(2, fixture.network.requests)
                    assertEquals(sessionId, host.schedules.list().single().agentSessionId)

                    // Re-granting a version that no longer is live cannot re-execute the definition.
                    host.actors.models.authorizeDefinition(created.id, created.version)
                    host.schedules.replan(created.id)
                    assertEquals(1, host.schedules.listRuns(created.id).size)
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

private const val AGENT_MODEL_REQUIRED = "WORKFLOW_AGENT_MODEL_REQUIRED"

internal fun durableAssistant(chat: com.deepstudent.platform.database.SqlDatabase, sessionId: String): Long = chat.query(
    "SELECT COUNT(*) FROM chat_v2_messages WHERE session_id=? AND role='assistant'",
    listOf(SqlValue.Text(sessionId)),
) { it.long(0) }.single()
