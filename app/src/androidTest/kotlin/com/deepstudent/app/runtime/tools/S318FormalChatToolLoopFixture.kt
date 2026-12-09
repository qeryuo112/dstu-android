package com.deepstudent.app.runtime.tools

import android.os.Process
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.MainRuntimeResources
import com.deepstudent.app.runtime.chatConversation
import com.deepstudent.app.runtime.fixtureModel
import com.deepstudent.app.script.awaitTerminal
import com.deepstudent.app.script.awaitToolTicket
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTreeLimits
import com.deepstudent.features.chat.api.readUnsigned
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.CapabilityAddress
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.TaskCursor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal suspend fun withS318FormalChat(app: DstuApplication, run: suspend S318FormalChatToolLoopFixture.() -> Unit) {
    val ports = app.chatConversation()
    val storage = app.storage()
    val fixture = S318FormalChatToolLoopFixture(ports, app.runtime(), storage.chatDatabase(), storage.chatUsageDatabase())
    var failure: Throwable? = null
    try {
        fixture.run()
    } catch (thrown: Throwable) {
        failure = thrown
        throw thrown
    } finally {
        withContext(NonCancellable) {
            val cleanup = runCatching { fixture.close() }.exceptionOrNull()
            if (cleanup != null) {
                failure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }
}

internal class S318FormalChatToolLoopFixture(
    private val ports: ChatConversationPorts,
    private val runtime: MainRuntimeResources,
    private val chat: SqlDatabase,
    private val usage: SqlDatabase,
) {
    val sessionId = "sess_s318_${UUID.randomUUID()}"
    private val requestId = "s318-${UUID.randomUUID()}"
    private var submitted: TaskId? = null
    private val taskId get() = checkNotNull(submitted) { "formal chat was not submitted" }
    private val peers = mutableListOf<MockWebServer>()
    private val gates = mutableListOf<CountDownLatch>()

    fun responseGate(): CountDownLatch = CountDownLatch(1).also { gates += it }

    fun peer(vararg responses: () -> MockResponse): MockWebServer {
        val next = AtomicInteger()
        return MockWebServer().apply {
            peers += this
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    responses.getOrNull(next.getAndIncrement())?.invoke() ?: MockResponse().setResponseCode(500)
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
            val proxies = ProxySelector.getDefault()?.select(URI("http://127.0.0.1:$port/v1/chat/completions"))
            check(proxies == null || (proxies.isNotEmpty() && proxies.all { it.type() == Proxy.Type.DIRECT })) {
                "the formal fixture requires direct loopback traffic"
            }
        }
    }

    fun model(
        peer: MockWebServer,
        name: String = "gpt-4o-mini",
        maxRounds: Long? = null,
        maxToolCalls: ULong = ChatTreeLimits().maxToolCalls,
        supportsTools: Boolean = true,
    ): ChatGenerationModel {
        check(peer in peers) { "the provider route must use this fixture's peer" }
        val base = "http://127.0.0.1:${peer.port}/v1"
        val config = "cfg_s318_${UUID.randomUUID()}"
        val root =
            ChatRunBudget("sess_s318_budget_${UUID.randomUUID()}", maxRounds, treeLimits = ChatTreeLimits(maxToolCalls = maxToolCalls))
        val route = JsonValue.parseObject(
            """{
                "vendor":{"id":"vendor","providerType":"custom","name":"formal fixture","baseUrl":"$base","authMode":"none",
                    "protocol":"openai_chat_completions","headers":{}},
                "profile":{"id":"$config","vendorId":"vendor","model":"$name","label":"$name","adapter":"general",
                    "protocol":"openai_chat_completions","parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},
                    "reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
                    "capabilities":{"text":true,"streaming":true,"tools":$supportsTools,"images":false,"audio":false,"video":false},
                    "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}
               }""",
        )
        return ChatGenerationModel(name, config, route, budget = root, confirmation = fixtureModel(base, name))
    }

    suspend fun submit(vararg models: ChatGenerationModel) {
        check(submitted == null) { "one parent task per formal scenario" }
        val request = ChatGenerationRequest(requestId, sessionId, null, ChatGenerationIntent.Send("Add the integer pairs"), models.toList())
        withContext(NonCancellable) { submitted = ports.generation.submit(request).taskId }
    }

    suspend fun await(state: RuntimeState): RuntimeTaskGeneration {
        val terminal = awaitTerminal(runtime, taskId)
        assertEquals(state, terminal.state)
        return RuntimeTaskGeneration(taskId, terminal.ownership.generation)
    }

    suspend fun cancel() {
        assertEquals(RuntimeCancelResult.Requested(taskId), ports.generation.cancel(taskId))
    }

    suspend fun cancelVariant(id: String) {
        assertTrue(ports.generation.cancelVariant(taskId, sessionId, id))
    }

    suspend fun ticket(after: CapabilityAddress? = null, target: String = "APP", uid: Int = Process.myUid()): CapabilityTicket =
        awaitToolTicket(runtime, taskId, after).also { ticket ->
            val task = checkNotNull(runtime.controller.snapshot(taskId))
            assertEquals(RuntimeState.WAITING_APPROVAL, task.state)
            assertEquals(RuntimeTaskGeneration(taskId, task.ownership.generation), ticket.address.task)
            assertEquals(target, ticket.binding.target.value)
            assertEquals(uid, ticket.binding.uid)
            assertTrue(ticket.binding.caller.value.startsWith("caller.chat."))
            assertTrue(ticket.operation.value.startsWith("tools.invoke."))
        }

    suspend fun approve(ticket: CapabilityTicket): Boolean = runtime.capabilities.decide(ticket.address, allow = true)

    suspend fun deny(ticket: CapabilityTicket): Boolean = runtime.capabilities.decide(ticket.address, allow = false)

    suspend fun pendingAddresses(): List<CapabilityAddress> = withTimeout(10_000) {
        runtime.capabilities.pending().first().filter { it.address.task.taskId == taskId }.map { it.address }
    }

    suspend fun assertApprovalRows(owner: RuntimeTaskGeneration, vararg expected: Pair<CapabilityTicket, RuntimeApprovalState>) {
        val rows = runtime.ledger.approvals(owner, null, 20)
        assertEquals(expected.size, rows.size)
        for ((ticket, state) in expected) {
            assertEquals(owner, ticket.address.task)
            val stored = rows.single { it.id == ticket.address.id }
            assertEquals(ticket.operation, stored.operation)
            assertEquals(ticket.binding, stored.binding)
            assertEquals(state, stored.state)
        }
    }

    suspend fun authorizedIds(owner: RuntimeTaskGeneration): List<String> = runtime.ledger.audit(owner, TaskCursor.ZERO, 50)
        .filter { it.code.value == "authorized" }.map { it.id.value }

    suspend fun history(): ChatConversation = checkNotNull(ports.history.snapshot(sessionId)).conversation

    fun committedToolIds(): List<String> = chat.readSnapshot {
        query(
            """SELECT b.tool_call_id FROM chat_v2_blocks b JOIN chat_v2_messages m ON m.id=b.message_id
               WHERE m.session_id=? AND b.block_type='mcp_tool' AND b.deleted_at IS NULL ORDER BY b.block_index""",
            listOf(SqlValue.Text(sessionId)),
        ) { it.text(0) }
    }

    fun factStates(owner: RuntimeTaskGeneration): List<String> = chat.query(
        "SELECT state FROM __android_chat_turn_facts WHERE task_id=? AND generation=? AND session_id=?",
        listOf(SqlValue.Text(owner.taskId.value), SqlValue.Integer(owner.generation), SqlValue.Text(sessionId)),
    ) { it.text(0) }

    fun receipts(): List<S318FormalUsage> = usage.query(
        "SELECT prompt_tokens,completion_tokens,total_tokens,token_source,status FROM llm_usage_logs WHERE run_id=?",
        listOf(SqlValue.Text(taskId.value)),
    ) { S318FormalUsage(it.long(0), it.long(1), it.long(2), it.text(3), it.text(4)) }

    fun budget(model: ChatGenerationModel): S318FormalBudget? = chat.readSnapshot {
        query(
            """SELECT local.rounds, snapshot.usage_json FROM __android_chat_budget local
               JOIN budget_snapshots snapshot ON snapshot.root_id=local.root_id WHERE local.root_id=?""",
            listOf(SqlValue.Text(checkNotNull(model.budget).rootId)),
        ) { S318FormalBudget(it.long(0), JsonValue.parseObject(it.text(1)).readUnsigned("toolCalls")) }.singleOrNull()
    }

    suspend fun awaitToolReservation(model: ChatGenerationModel): S318FormalBudget = withTimeout(15_000) {
        var value = withContext(Dispatchers.IO) { budget(model) }
        while (value?.toolCalls != 1uL) {
            delay(15)
            value = withContext(Dispatchers.IO) { budget(model) }
        }
        checkNotNull(value)
    }

    suspend fun close() {
        gates.forEach(CountDownLatch::countDown)
        var failure = runCatching {
            submitted?.let { id ->
                if (runtime.controller.snapshot(id)?.state?.terminal != true) {
                    ports.generation.cancel(id)
                    awaitTerminal(runtime, id)
                }
            }
        }.exceptionOrNull()
        peers.asReversed().forEach { peer ->
            runCatching { withContext(Dispatchers.IO) { peer.close() } }.onFailure { thrown ->
                val previous = failure
                if (previous == null) failure = thrown else previous.addSuppressed(thrown)
            }
        }
        failure?.let { throw it }
    }
}

internal data class S318FormalBudget(val rounds: Long, val toolCalls: ULong)
internal data class S318FormalUsage(val input: Long, val output: Long, val total: Long, val source: String, val state: String)

internal fun s318Sse(frames: List<String>): MockResponse = MockResponse().setHeader("Content-Type", "text/event-stream")
    .setBody(frames.joinToString(separator = "") { "data: $it\n\n" })

internal fun s318WithUsage(frames: List<String>, input: Int, output: Int): List<String> = frames.dropLast(1) + listOf(
    """{"choices":[],"usage":{"prompt_tokens":$input,"completion_tokens":$output,"total_tokens":${input + output}}}""",
    frames.last(),
)

internal fun CountDownLatch.awaitS318Response(frames: List<String>): MockResponse =
    if (await(20, TimeUnit.SECONDS)) s318Sse(frames) else MockResponse().setResponseCode(504)

internal fun expectedFormalChatTools(): List<JsonValue> = (expectedAdvertisedTools() as JsonValue.Array).values + listOf(
    JsonValue.parseObject(
        """{
            "type":"function",
            "function":{
                "name":"builtin-memory_search",
                "description":"Search personal memories in the memory folder",
                "parameters":{
                    "type":"object",
                    "properties":{
                        "query":{"type":"string","minLength":1,"maxLength":512},
                        "topK":{"type":"integer","minimum":1,"maximum":10}
                    },
                    "required":["query"],
                    "additionalProperties":false
                }
            }
        }""",
    ),
    JsonValue.parseObject(
        """{
            "type":"function",
            "function":{
                "name":"builtin-memory_read",
                "description":"Read one personal memory by note ID",
                "parameters":{
                    "type":"object",
                    "properties":{"noteId":{"type":"string","minLength":1,"maxLength":128}},
                    "required":["noteId"],
                    "additionalProperties":false
                }
            }
        }""",
    ),
    JsonValue.parseObject(
        """{
            "type":"function",
            "function":{
                "name":"builtin-memory_write",
                "description":"Write a personal memory with an idempotency key",
                "parameters":{
                    "type":"object",
                    "properties":{
                        "idempotencyKey":{"type":"string","minLength":1,"maxLength":200},
                        "title":{"type":"string","minLength":1,"maxLength":500},
                        "content":{"type":"string","minLength":1,"maxLength":12000},
                        "tags":{"type":"array","items":{"type":"string"},"maxItems":100}
                    },
                    "required":["idempotencyKey","title","content"],
                    "additionalProperties":false
                }
            }
        }""",
    ),
) + expectedUnpreparedDeviceTools()

internal fun expectedUnpreparedDeviceTools(): List<JsonValue> = listOf(
    expectedDeviceTool(
        "builtin-terminal_session_open",
        "Open a named App terminal session for this conversation.",
        "session_name",
        """{"type":"string","minLength":1,"maxLength":40}""",
    ),
    expectedDeviceTool(
        "builtin-terminal_session_screen",
        "Read the visible screen and status of this conversation's Agent-owned terminal.",
        "session_id",
        """{"type":"string","minLength":1,"maxLength":64}""",
    ),
    expectedDeviceTool(
        "builtin-terminal_session_close",
        "Close this conversation's Agent-owned terminal session.",
        "session_id",
        """{"type":"string","minLength":1,"maxLength":64}""",
    ),
    expectedDeviceTool(
        "builtin-environment_package_plan",
        "Read the declared Linux package plan. On TARGET_UNAVAILABLE: 请在工作台的「环境安装」准备 Linux 环境后重试。",
        "recipe_id",
        """{"type":"string","enum":["git","project-venv"]}""",
    ),
)

private fun expectedDeviceTool(name: String, description: String, argument: String, schema: String): JsonValue = JsonValue.obj(
    "type" to JsonValue.text("function"),
    "function" to JsonValue.obj(
        "name" to JsonValue.text(name),
        "description" to JsonValue.text(description),
        "parameters" to JsonValue.obj(
            "type" to JsonValue.text("object"),
            "properties" to JsonValue.obj(argument to JsonValue.parseObject(schema)),
            "required" to JsonValue.array(listOf(JsonValue.text(argument))),
            "additionalProperties" to JsonValue.bool(false),
        ),
    ),
)

internal suspend fun MockWebServer.s318Request(
    model: ChatGenerationModel,
    assertTools: (JsonValue?) -> Unit = { assertEquals(JsonValue.array(expectedFormalChatTools()), it) },
): JsonValue.Object = withContext(Dispatchers.IO) {
    val received = checkNotNull(takeRequest(10, TimeUnit.SECONDS)) { "expected a loopback chat request" }
    assertEquals("POST", received.method)
    assertEquals("/v1/chat/completions", received.path)
    assertTrue(
        "no credential on the loopback request",
        received.getHeader("Authorization") == null && received.getHeader("x-api-key") == null,
    )
    val body = JsonValue.parseObject(received.body.readUtf8())
    assertEquals(JsonValue.text(model.modelId), body["model"])
    assertTools(body["tools"])
    body
}
