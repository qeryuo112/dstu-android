package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.MainChatConversationRuntime
import com.deepstudent.app.runtime.MainChatGenerationTransport
import com.deepstudent.app.runtime.MainChatModelPolicy
import com.deepstudent.app.runtime.MainCompiledChatContext
import com.deepstudent.app.runtime.MainGenerationAttachments
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.runtime.mainProviderAdapters
import com.deepstudent.app.runtime.script.ScriptCompletionSource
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
import com.deepstudent.features.chat.api.ChatTreeLimits
import com.deepstudent.features.chat.api.readUnsigned
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.backend.context.InjectedContext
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
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.script.api.ScriptEngine
import com.deepstudent.services.script.api.ScriptExecutionRequest
import com.deepstudent.services.script.api.ScriptExecutionResult
import com.deepstudent.services.script.api.ScriptExecutionStats
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.api.ScriptToolResult
import com.deepstudent.services.script.data.SqlS321PtcReceiptStore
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
import java.time.Instant
import java.util.UUID

internal class S321PtcBridgeFixture(private val root: File, vararg replies: List<String>) : AutoCloseable {
    private val base = S317CapabilityFixture(root, confirmationMillis = 25_000)
    private val usage = DatabaseFactory.openShared(root.resolve("usage.db"), SharedDatabase.LLM_USAGE, migrations)
    private val peers = replies.map { ProviderReplayPeer(ProviderReplayReply.sse(it)) }
    private val network = S318RouteGuardTransport(peers)
    private val job = SupervisorJob()
    private val repository = SqlChatRepository(base.chat)
    private val tools = MainRuntimeTools(base.broker, base.binding().uid, NoopLogger)
    private val script = DatabaseFactory.openLocal(root.resolve("script.db"))
    private val receipts = SqlS321PtcReceiptStore(script)
    private val authority = MainPtcAuthority(repository)
    private val conversation = createConversation()
    val controller: RuntimeController = createController().also { authority.bind(it, receipts, NoopLogger) }
    private val generation = conversation.ports(controller).generation
    private var enableLease: AutoCloseable? = null
    val broker get() = base.broker
    val ledger get() = base.ledger
    val requests get() = network.attempts
    private val session = "sess_s321_bridge_${UUID.randomUUID()}"

    suspend fun submit(enable: Boolean = true, toolLimit: ULong? = 8uL, supportsTools: Boolean = true): TaskId {
        val now = Instant.now().toString()
        repository.save(ChatConversation(ChatSession(session, "general_chat", now, now), emptyList(), emptyList()))
        if (enable) enableLease = authority.host.enable(session)
        val request =
            ChatGenerationRequest(
                "s321-case",
                session,
                null,
                ChatGenerationIntent.Send("Synthetic question"),
                listOf(model(toolLimit, supportsTools)),
            )
        return generation.submit(request).taskId
    }

    suspend fun request(index: Int): JsonValue.Object = peers[index].captured().let {
        assertEquals("POST", it.method)
        assertEquals("/v1/chat/completions", it.path)
        assertFalse(it.headers.containsKey("authorization"))
        JsonValue.parseObject(it.body)
    }

    suspend fun ticket(task: TaskId, child: Boolean = false) = withTimeout(8_000) {
        broker.pending().first { tickets -> tickets.any { (it.address.task.taskId != task) == child } }
            .single { (it.address.task.taskId != task) == child }
    }

    suspend fun terminal(id: TaskId): RuntimeSnapshot = withTimeout(8_000) {
        checkNotNull(controller.observeSnapshots(id).first { it?.state?.terminal == true && it.ownership.ownerId == null })
    }

    suspend fun cancel(id: TaskId) = generation.cancel(id)

    suspend fun blocks() = checkNotNull(repository.load(session)).blocks.filter { it.type == "mcp_tool" }

    fun children() =
        base.runtime.query("SELECT task_id FROM runtime_tasks WHERE kind=?", listOf(SqlValue.Text(MainPtcChildTasks.KIND.value))) {
            TaskId.parse(it.text(0))
        }

    fun reservedCalls() = base.chat.query("SELECT usage_json FROM budget_snapshots WHERE root_id=?", listOf(SqlValue.Text(session))) {
        JsonValue.parseObject(it.text(0)).readUnsigned("toolCalls")
    }.single()

    private fun createConversation(): MainChatConversationRuntime {
        val config = ProviderConfigResolver()
        val access = ProviderCallAccess({ error("loopback does not use credentials") }, mainProviderAdapters(network, NoopLogger, false))
        val loop = S318ProviderToolLoop(config, access, tools.catalog, tools.dispatcher, S318RejectingArtifacts())
        val source = MainChatTurnSource { _, _ ->
            MainChatTurnFeatures(
                additionalReferences = listOf(InjectedContext.FormattedBlock.Text("<selected_skill>synthetic</selected_skill>")),
            )
        }
        val transport = MainChatGenerationTransport(
            config,
            access,
            MainCompiledChatContext(SqlChatContextHistoryReader { base.chat }, ContextCompiler()),
            MainChatModelPolicy(FrozenModelCapabilityDirectory(), TiktokenTokenizer()),
            MainGenerationAttachments { _, _ -> null },
            MainProviderToolRound(loop, tools, MainPtcTurnSource(source, authority, NoopLogger)),
        )
        return MainChatConversationRuntime.create({ base.chat }, { usage }, transport, NoopLogger)
    }

    private fun createController(): RuntimeController {
        val child = MainPtcChildHandler(authority::parentTasks, receipts, tools, SyntheticPtcEngine)
        val registry = HandlerRegistry(
            mapOf(ChatGenerationTask.KIND to conversation.handler, MainPtcChildTasks.KIND to child),
            mapOf(ChatGenerationTask.KIND to conversation.completion, MainPtcChildTasks.KIND to ScriptCompletionSource(receipts)),
        )
        val scope = CoroutineScope(job + Dispatchers.Default)
        val lease = LeaseManager(ledger, base.clock, "main:s321-bridge", Duration.ofSeconds(30))
        val supervisor = TaskSupervisor(scope, ledger, lease, registry, base.clock, NoopLogger)
        return RuntimeController(ledger, supervisor, TaskIdSource { TaskId.parse("task_${UUID.randomUUID()}") }, base.clock)
    }

    private fun model(toolLimit: ULong?, supportsTools: Boolean): ChatGenerationModel {
        val baseUrl = S318RouteGuardTransport.EXPECTED_URL.substringBeforeLast("/chat/completions")
        val route = JsonValue.parseObject(
            """{
                "vendor":{"id":"vendor","providerType":"custom","name":"synthetic PTC fixture","baseUrl":"$baseUrl","authMode":"none",
                    "protocol":"openai_chat_completions","headers":{}},
                "profile":{"id":"cfg_s321","vendorId":"vendor","model":"gpt-4o-mini","label":"Synthetic","adapter":"general",
                    "protocol":"openai_chat_completions","parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},
                    "reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
                    "capabilities":{"text":true,"streaming":true,"tools":$supportsTools,"images":false,"audio":false,"video":false},
                    "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}
            }""",
        )
        return ChatGenerationModel(
            "gpt-4o-mini",
            "cfg_s321",
            route,
            budget = toolLimit?.let { ChatRunBudget(session, treeLimits = ChatTreeLimits(maxToolCalls = it)) },
            confirmation = ChatModelConfirmation(baseUrl, "gpt-4o-mini", 16_384),
        )
    }

    override fun close() {
        runBlocking { job.cancelAndJoin() }
        enableLease?.close()
        network.close()
        peers.forEach(ProviderReplayPeer::close)
        script.close()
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

private object SyntheticPtcEngine : ScriptEngine {
    override fun execute(request: ScriptExecutionRequest): ScriptExecutionResult {
        val arguments = JsonValue.Object.Builder().put("a", 1).put("b", 2).build()
        val stats = ScriptExecutionStats()
        return when (val result = request.tools.call(S316BuiltinToolCatalog.ADD, arguments)) {
            is ScriptToolResult.Success -> ScriptExecutionResult.Success(result.value, stats)
            is ScriptToolResult.Fatal -> ScriptExecutionResult.Failure(result.kind, result.message, stats)
            is ScriptToolResult.Failure -> ScriptExecutionResult.Failure(ScriptFailureKind.SCRIPT, result.code, stats)
        }
    }
}

internal fun s321ToolFrames(name: String, arguments: JsonValue.Object, id: String = "call-ptc"): List<String> {
    val call = JsonValue.Object.Builder().put("index", 0).put("id", id).put("type", "function")
        .put("function", JsonValue.Object.Builder().put("name", name).put("arguments", arguments.literal()).build()).build()
    return listOf(
        """{"choices":[{"delta":{"tool_calls":[${call.literal()}]}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        """{"choices":[],"usage":{"prompt_tokens":6,"completion_tokens":2,"total_tokens":8}}""",
        "[DONE]",
    )
}
