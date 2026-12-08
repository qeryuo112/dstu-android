package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.goal.S323GoalFixture
import com.deepstudent.app.runtime.goal.s323Model
import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.s323Tool
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.notes.api.MemoryNote
import com.deepstudent.features.notes.api.MemoryNotes
import com.deepstudent.features.notes.api.WriteMemory
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class S325HeadlessMemory : MemoryNotes {
    private val note = MemoryNote("memory_s325_private", "私有备忘", "needle-s325-private", emptyList(), "2026-12-08T00:00:00Z")
    val searches = AtomicInteger()

    override suspend fun searchMemory(query: String, topK: Int): List<MemoryNote> {
        searches.incrementAndGet()
        return listOf(note)
    }

    override suspend fun readMemory(noteId: String): MemoryNote? = note.takeIf { it.id == noteId }

    override suspend fun writeMemory(command: WriteMemory): MemoryNote = note

    override suspend fun appendMemoryActivity(idempotencyKey: String, entry: String) = Unit

    override suspend fun isMemoryPrivacyMode(): Boolean = false

    override suspend fun setMemoryPrivacyMode(enabled: Boolean) = Unit

    override suspend fun isMemoryAutoExtractEnabled(): Boolean = true

    override suspend fun setMemoryAutoExtractEnabled(enabled: Boolean) = Unit
}

internal fun s325Request(
    prompt: String,
    mode: AutomationAgentMode = AutomationAgentMode.ISOLATED,
    runId: String = "run_s325_1",
    timeoutSeconds: Long = 30,
) = AutomationAgentRequest(
    automationId = "automation_s325",
    runId = runId,
    attempt = 1,
    mode = mode,
    prompt = prompt,
    model = s323Model(),
    timeoutSeconds = timeoutSeconds,
)

internal suspend fun com.deepstudent.app.runtime.goal.S323GoalNetwork.awaitRequest() {
    while (requests == 0) kotlinx.coroutines.delay(10)
}

internal fun count(fixture: S323GoalFixture, sql: String, text: String?): Long {
    val args = text?.let { listOf(SqlValue.Text(it)) } ?: emptyList()
    return fixture.chat.query(sql, args) { it.long(0) }.singleOrNull() ?: 0L
}

class S325HeadlessAgentTurnTest {
    @Test
    fun automationTurnAdvertisesOnlyBuiltinAddAndExecutesAfterBrokerApproval() = runBlocking {
        val root = Files.createTempDirectory("s325-headless-agent").toFile()
        val memory = S325HeadlessMemory()
        try {
            val replies = listOf(
                s323Tool("builtin-script_add", """{"a":2,"b":3}"""),
                s323Text("结果 5"),
            )
            withS323GoalRuntime(root, replies, memoryNotes = memory) { fixture, peers ->
                val tickets = CopyOnWriteArrayList<String>()
                val approvals = launch {
                    fixture.broker.pending().collect { pending ->
                        if (pending.isEmpty()) return@collect
                        assertEquals(1, pending.size)
                        val ticket = pending.single()
                        tickets += ticket.address.id.value
                        assertTrue(fixture.broker.decide(ticket.address, allow = true))
                    }
                }
                val result = try {
                    MainAutomationAgent(fixture.ports.generation).run(s325Request("自动化回合"))
                } finally {
                    approvals.cancelAndJoin()
                }
                fixture.drain()

                assertEquals(fixture.generationFailureCode, AutomationAgentStatus.SUCCEEDED, result.status)
                assertEquals("结果 5", result.summary)
                assertEquals(null, result.code)
                assertEquals(1, tickets.size)
                assertEquals(2, fixture.network.requests)
                assertEquals(0, memory.searches.get())
                assertEquals(true, result.sessionId.startsWith(AutomationSessions.PREFIX))

                val body = peers[0].captured().body
                val tools = JsonValue.parseObject(body)["tools"] as JsonValue.Array
                val names = tools.values.map {
                    (it as JsonValue.Object)["function"]!!.let { fn -> (fn as JsonValue.Object)["name"]!!.literal().trim('"') }
                }
                assertEquals(listOf("builtin-script_add"), names)
                assertEquals(false, body.contains("needle-s325-private"))
                assertEquals(false, body.contains("个人偏好"))

                assertEquals(
                    1L,
                    count(fixture, "SELECT COUNT(*) FROM chat_v2_messages WHERE session_id=? AND role='assistant'", result.sessionId),
                )
                assertEquals(
                    true,
                    count(
                        fixture,
                        "SELECT COUNT(*) FROM chat_v2_blocks WHERE message_id IN (SELECT id FROM chat_v2_messages WHERE session_id=?)",
                        result.sessionId,
                    ) >= 1L,
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

class S325HeadlessCancelTest {
    @Test
    fun cancellingTheParentStopsTheNetworkAndCancelsTheAcceptedChatTask() = runBlocking {
        val root = Files.createTempDirectory("s325-headless-cancel").toFile()
        val entered = CompletableDeferred<Unit>()
        val handles = CompletableDeferred<com.deepstudent.services.runtime.api.TaskHandle>()
        try {
            val delta = """{"choices":[{"delta":{"content":"part"},"finish_reason":null}]}"""
            val replies = listOf(com.deepstudent.app.runtime.ProviderReplayReply.sse(listOf(delta), keepOpen = true))
            withS323GoalRuntime(root, replies, beforeProviderResponse = { entered.complete(Unit) }) { fixture, peers ->
                val recording = object : com.deepstudent.features.chat.api.ChatGenerationOperations
                by fixture.ports.generation {
                    override suspend fun submit(
                        request: com.deepstudent.features.chat.api.ChatGenerationRequest,
                    ): com.deepstudent.services.runtime.api.TaskHandle =
                        fixture.ports.generation.submit(request).also { handles.complete(it) }
                }
                val agent = async {
                    runCatching { MainAutomationAgent(recording).run(s325Request("取消", runId = "run_cancel", timeoutSeconds = 120)) }
                }
                withTimeout(30_000) { entered.await() }
                val handle = withTimeout(30_000) { handles.await() }
                agent.cancelAndJoin()
                val state = withTimeout(30_000) {
                    while (true) {
                        val snapshot = fixture.controller.snapshot(handle.taskId)
                        if (snapshot?.state?.terminal == true) return@withTimeout snapshot.state
                        delay(20)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
                withTimeout(30_000) { while (!peers[0].disconnected()) delay(20) }
                assertEquals(
                    "failure=${fixture.generationFailureCode}",
                    com.deepstudent.services.runtime.api.RuntimeState.CANCELLED,
                    state,
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellingAfterTheHandleIsAcceptedStillCancelsTheChatTask() = runBlocking {
        val root = Files.createTempDirectory("s325-headless-handoff").toFile()
        val handles = CompletableDeferred<com.deepstudent.services.runtime.api.TaskHandle>()
        try {
            val delta = """{"choices":[{"delta":{"content":"part"},"finish_reason":null}]}"""
            val replies = listOf(com.deepstudent.app.runtime.ProviderReplayReply.sse(listOf(delta), keepOpen = true))
            withS323GoalRuntime(root, replies) { fixture, peers ->
                val recording = object : com.deepstudent.features.chat.api.ChatGenerationOperations
                by fixture.ports.generation {
                    override suspend fun submit(
                        request: com.deepstudent.features.chat.api.ChatGenerationRequest,
                    ): com.deepstudent.services.runtime.api.TaskHandle = fixture.ports.generation.submit(request).also {
                        // The ledger has accepted the task but network has not been reached yet.
                        handles.complete(it)
                    }
                }
                val agent = async {
                    runCatching { MainAutomationAgent(recording).run(s325Request("交接", runId = "run_handoff", timeoutSeconds = 120)) }
                }
                val handle = withTimeout(30_000) { handles.await() }
                assertEquals(false, fixture.network.requests > 0 && !handles.isCompleted)
                agent.cancelAndJoin()
                val state = withTimeout(30_000) {
                    while (true) {
                        val snapshot = fixture.controller.snapshot(handle.taskId)
                        if (snapshot?.state?.terminal == true) return@withTimeout snapshot.state
                        delay(20)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
                assertEquals("failure=${fixture.generationFailureCode}", true, state.terminal)
                assertEquals(
                    "provider must not have been reached after an immediate handoff cancel",
                    0,
                    fixture.network.requests,
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellingWhileAwaitingApprovalWithdrawsTheTicketAndOpensNoSecondRequest() = runBlocking {
        val root = Files.createTempDirectory("s325-headless-ticket").toFile()
        val tickets = CompletableDeferred<com.deepstudent.services.runtime.api.CapabilityAddress>()
        val handles = CompletableDeferred<com.deepstudent.services.runtime.api.TaskHandle>()
        try {
            val replies = listOf(s323Tool("builtin-script_add", """{"a":2,"b":3}"""))
            withS323GoalRuntime(root, replies) { fixture, peers ->
                val watching = launch {
                    val ticket = fixture.broker.pending().first { it.isNotEmpty() }.single()
                    tickets.complete(ticket.address)
                }
                val recording = object : com.deepstudent.features.chat.api.ChatGenerationOperations
                by fixture.ports.generation {
                    override suspend fun submit(
                        request: com.deepstudent.features.chat.api.ChatGenerationRequest,
                    ): com.deepstudent.services.runtime.api.TaskHandle =
                        fixture.ports.generation.submit(request).also { handles.complete(it) }
                }
                val agent = async {
                    runCatching { MainAutomationAgent(recording).run(s325Request("待批", runId = "run_ticket", timeoutSeconds = 120)) }
                }
                val address = withTimeout(30_000) { tickets.await() }
                val handle = withTimeout(30_000) { handles.await() }
                agent.cancelAndJoin()
                watching.cancelAndJoin()
                val state = withTimeout(30_000) {
                    while (true) {
                        val snapshot = fixture.controller.snapshot(handle.taskId)
                        if (snapshot?.state?.terminal == true) return@withTimeout snapshot.state
                        delay(20)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
                assertEquals("failure=${fixture.generationFailureCode}", true, state.terminal)
                assertEquals(false, fixture.broker.decide(address, allow = true))
                assertEquals(1, fixture.network.requests)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectingTheRealTicketYieldsDeniedResultWithoutSum() = runBlocking {
        val root = Files.createTempDirectory("s325-headless-deny").toFile()
        try {
            val replies = listOf(s323Tool("builtin-script_add", """{"a":2,"b":3}"""), s323Text("已拒绝"))
            withS323GoalRuntime(root, replies) { fixture, peers ->
                val denying = launch {
                    val ticket = fixture.broker.pending().first { it.isNotEmpty() }.single()
                    assertTrue(fixture.broker.decide(ticket.address, allow = false))
                }
                val result = try {
                    MainAutomationAgent(fixture.ports.generation).run(s325Request("拒绝票", runId = "run_deny"))
                } finally {
                    denying.cancelAndJoin()
                }
                fixture.drain()
                assertEquals(fixture.generationFailureCode, AutomationAgentStatus.SUCCEEDED, result.status)
                assertEquals(2, fixture.network.requests)
                val second = peers[1].captured().body
                assertEquals(true, second.contains("DENIED"))
                assertEquals(false, second.contains("\"sum\""))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun namedRunsAreRealSuccessesThatReuseOneSessionAndIsolatedIsSeparate() = runBlocking {
        val root = Files.createTempDirectory("s325-headless-sessions").toFile()
        try {
            val marker = "S325-NAMED-MARKER"
            val replies = listOf(
                s323Text("$marker 一"),
                s323Text("$marker 二"),
                s323Text("隔离"),
            )
            withS323GoalRuntime(root, replies) { fixture, peers ->
                val agent = MainAutomationAgent(fixture.ports.generation)
                val first = agent.run(s325Request("一次", mode = AutomationAgentMode.NAMED, runId = "run_n1"))
                fixture.drain()
                val second = agent.run(s325Request("二次", mode = AutomationAgentMode.NAMED, runId = "run_n2"))
                fixture.drain()
                val isolated = agent.run(s325Request("三次", mode = AutomationAgentMode.ISOLATED, runId = "run_n1"))
                fixture.drain()

                assertEquals(fixture.generationFailureCode, AutomationAgentStatus.SUCCEEDED, first.status)
                assertEquals(AutomationAgentStatus.SUCCEEDED, second.status)
                assertEquals(AutomationAgentStatus.SUCCEEDED, isolated.status)
                assertEquals(first.sessionId, second.sessionId)
                assertEquals(true, first.sessionId.startsWith(AutomationSessions.PREFIX))
                assertEquals(64, first.sessionId.removePrefix(AutomationSessions.PREFIX).length)
                assertEquals(false, isolated.sessionId == first.sessionId)

                val namedSecond = peers[1].captured().body
                assertEquals(true, namedSecond.contains(marker))
                val isolatedThird = peers[2].captured().body
                assertEquals(false, isolatedThird.contains(marker))
                assertEquals(false, isolatedThird.contains("真实用户请求"))
                assertEquals(
                    1L,
                    count(fixture, "SELECT COUNT(*) FROM chat_v2_sessions WHERE id=?", isolated.sessionId),
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
