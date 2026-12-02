package com.deepstudent.app.runtime.subagent

import com.deepstudent.app.runtime.MainChatConversationRuntime
import com.deepstudent.app.runtime.MainChatGenerationTransport
import com.deepstudent.app.runtime.MainChatModelPolicy
import com.deepstudent.app.runtime.MainCompiledChatContext
import com.deepstudent.app.runtime.MainGenerationAttachments
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.agent.MainWorkspaceTurnSource
import com.deepstudent.app.runtime.agent.S319WorkspaceReplayPort
import com.deepstudent.app.runtime.agent.chatWorkspaceRoot
import com.deepstudent.app.runtime.mainProviderAdapters
import com.deepstudent.app.runtime.tools.MainProviderToolRound
import com.deepstudent.app.runtime.tools.MainRuntimeTools
import com.deepstudent.app.runtime.tools.S317CapabilityFixture
import com.deepstudent.app.runtime.tools.S318ProviderToolLoop
import com.deepstudent.app.runtime.tools.S318RejectingArtifacts
import com.deepstudent.app.runtime.tools.S318RouteGuardTransport
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.ChatTokenPricing
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.backend.TiktokenTokenizer
import com.deepstudent.services.runtime.api.CapabilityAddress
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import java.io.File
import java.time.Duration
import java.util.UUID

internal class S322SubagentBridgeFixture(private val root: File, vararg replies: ProviderReplayReply) : AutoCloseable {
    private val base = S317CapabilityFixture(root, confirmationMillis = 25_000)
    private val usage = DatabaseFactory.openShared(root.resolve("usage.db"), SharedDatabase.LLM_USAGE, migrations)
    private val peers = replies.map(::ProviderReplayPeer)
    private val network = S318RouteGuardTransport(peers)
    private val job = SupervisorJob()
    val session = "sess_s322_bridge_${UUID.randomUUID()}"
    private val workspace = S319WorkspaceReplayPort(chatWorkspaceRoot(session))
    private val repository = SqlChatRepository(base.chat)
    private val tools = MainRuntimeTools(base.broker, base.binding().uid, NoopLogger)
    val authority = MainSubagentAuthority(base.ledger, workspace, { base.chat }, base.clock, NoopLogger)
    private val conversation = createConversation()
    val controller = createController()
    val generation = conversation.ports(controller).generation
    private var enablement: AutoCloseable? = null
    val broker get() = base.broker
    val chat get() = base.chat
    val requests get() = network.attempts

    suspend fun submit(maxRounds: Long, enabled: Boolean = true): TaskId {
        val now = base.clock.now().toString()
        repository.save(ChatConversation(ChatSession(session, "general_chat", now, now), emptyList(), emptyList()))
        if (enabled) enablement = authority.enable(session)
        val request = ChatGenerationRequest(
            "s322-case",
            session,
            null,
            ChatGenerationIntent.Send(S322_PARENT_TEXT),
            listOf(model(maxRounds)),
        )
        return generation.submit(request).taskId
    }

    fun disable() {
        enablement?.close()
        enablement = null
    }

    suspend fun request(index: Int): JsonValue.Object = peers[index].captured().let {
        assertEquals("POST", it.method)
        assertEquals("/v1/chat/completions", it.path)
        assertFalse(it.headers.containsKey("authorization"))
        JsonValue.parseObject(it.body)
    }

    suspend fun ticket(id: TaskId, after: CapabilityAddress? = null) = withTimeout(8_000) {
        broker.pending().first { list -> list.any { it.address.task.taskId == id && it.address != after } }
            .single { it.address.task.taskId == id && it.address != after }
    }

    suspend fun terminal(id: TaskId) = withTimeout(8_000) {
        checkNotNull(controller.observeSnapshots(id).first { it?.state?.terminal == true && it.ownership.ownerId == null })
    }

    suspend fun blocks() = checkNotNull(repository.load(session)).blocks.filter { it.type == "mcp_tool" }

    fun receivedUsage(id: TaskId) = usage.query(
        "SELECT prompt_tokens,completion_tokens,total_tokens,token_source FROM llm_usage_logs WHERE run_id=?",
        listOf(SqlValue.Text(id.value)),
    ) { listOf(it.long(0).toString(), it.long(1).toString(), it.long(2).toString(), it.text(3)) }

    fun openChatAgain() = DatabaseFactory.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations)

    private fun createConversation(): MainChatConversationRuntime {
        val config = ProviderConfigResolver()
        val access =
            ProviderCallAccess({ error("the synthetic route does not read credentials") }, mainProviderAdapters(network, NoopLogger, false))
        val loop = S318ProviderToolLoop(config, access, tools.catalog, tools.dispatcher, S318RejectingArtifacts())
        val rounds =
            MainProviderToolRound(loop, tools, MainWorkspaceTurnSource(workspace), MainSubagentTurnSource(authority, config, access))
        val transport = MainChatGenerationTransport(
            config,
            access,
            MainCompiledChatContext(SqlChatContextHistoryReader { base.chat }, ContextCompiler()),
            MainChatModelPolicy(FrozenModelCapabilityDirectory(), TiktokenTokenizer()),
            MainGenerationAttachments { _, _ -> null },
            rounds,
        )
        return MainChatConversationRuntime.create({ base.chat }, { usage }, transport, NoopLogger)
    }

    private fun createController(): RuntimeController {
        val registry =
            HandlerRegistry(
                mapOf(ChatGenerationTask.KIND to conversation.handler),
                mapOf(ChatGenerationTask.KIND to conversation.completion),
            )
        val supervisor = TaskSupervisor(
            CoroutineScope(job + Dispatchers.Default),
            base.ledger,
            LeaseManager(base.ledger, base.clock, "main:s322-bridge", Duration.ofSeconds(30)),
            registry,
            base.clock,
            NoopLogger,
        )
        return RuntimeController(base.ledger, supervisor, TaskIdSource { TaskId.parse("task_${UUID.randomUUID()}") }, base.clock)
    }

    private fun model(maxRounds: Long): ChatGenerationModel {
        val baseUrl = S318RouteGuardTransport.EXPECTED_URL.substringBeforeLast("/chat/completions")
        val route = JsonValue.parseObject(
            """{
                "vendor":{"id":"vendor","providerType":"custom","name":"synthetic fixture","baseUrl":"$baseUrl","authMode":"none",
                    "protocol":"openai_chat_completions","headers":{}},
                "profile":{"id":"cfg_s322","vendorId":"vendor","model":"gpt-4o-mini","label":"Synthetic","adapter":"general",
                    "protocol":"openai_chat_completions","parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},
                    "reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
                    "capabilities":{"text":true,"streaming":true,"tools":true,"images":false,"audio":false,"video":false},
                    "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}
            }""",
        )
        return ChatGenerationModel(
            "gpt-4o-mini",
            "cfg_s322",
            route,
            ChatRunBudget(session, maxRounds, pricing = ChatTokenPricing(1_000_000, 1_000_000)),
            confirmation = ChatModelConfirmation(baseUrl, "gpt-4o-mini", 16_384),
        )
    }

    override fun close() {
        runBlocking { job.cancelAndJoin() }
        disable()
        network.close()
        peers.forEach(ProviderReplayPeer::close)
        usage.close()
        base.close()
    }

    private companion object {
        val migrations = MigrationSource { path ->
            val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
                .first { it.resolve("config/schema/final-lock.json").isFile }
            project.resolve(path).readBytes()
        }
    }
}

internal const val S322_PARENT_TEXT = "private parent question"
internal const val S322_TOOL = "builtin-subagent_call"
internal const val S322_FIRST_TASK = "summarize synthetic facts A"
internal const val S322_SECOND_TASK = "summarize synthetic facts B"

internal fun s322ToolReply(vararg calls: Pair<String, String>): ProviderReplayReply {
    val declarations = calls.mapIndexed { index, (id, task) ->
        val function = JsonValue.obj(
            "name" to JsonValue.text(S322_TOOL),
            "arguments" to JsonValue.text(JsonValue.obj("task" to JsonValue.text(task)).literal()),
        )
        JsonValue.Object.Builder().put("index", index).put("id", id).put("type", "function").put("function", function).build()
    }
    return ProviderReplayReply.sse(
        listOf(
            """{"choices":[{"index":0,"delta":{"tool_calls":${JsonValue.array(declarations).literal()}}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            s322Usage(2, 1),
            "[DONE]",
        ),
    )
}

internal fun s322Stop(text: String, input: Int, output: Int) = ProviderReplayReply.sse(
    listOf(
        """{"choices":[{"index":0,"delta":{"content":${JsonValue.text(text).literal()}}}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
        s322Usage(input, output),
        "[DONE]",
    ),
)

private fun s322Usage(input: Int, output: Int) =
    """{"choices":[],"usage":{"prompt_tokens":$input,"completion_tokens":$output,"total_tokens":${input + output}}}"""
