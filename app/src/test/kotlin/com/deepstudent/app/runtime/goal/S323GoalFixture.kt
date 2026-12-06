package com.deepstudent.app.runtime.goal

import com.deepstudent.app.runtime.MainChatConversationRuntime
import com.deepstudent.app.runtime.MainChatGenerationTransport
import com.deepstudent.app.runtime.MainChatModelPolicy
import com.deepstudent.app.runtime.MainCompiledChatContext
import com.deepstudent.app.runtime.MainGenerationAttachments
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.mainProviderAdapters
import com.deepstudent.app.runtime.tools.MainProviderToolRound
import com.deepstudent.app.runtime.tools.MainRuntimeTools
import com.deepstudent.app.runtime.tools.S318ProviderToolLoop
import com.deepstudent.app.runtime.tools.S318RejectingArtifacts
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.goal.ChatGoalOperations
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.network.HttpLimits
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.platform.network.ResponseHead
import com.deepstudent.platform.network.SseEvent
import com.deepstudent.platform.network.SseLimits
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.backend.TiktokenTokenizer
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.runtime.data.SqlCapabilityEpochStore
import com.deepstudent.services.runtime.data.SqlTaskLedger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

internal class S323GoalFixture(
    val chat: SqlDatabase,
    val ports: ChatConversationPorts,
    val goals: ChatGoalOperations,
    val controller: RuntimeController,
    val broker: CapabilityBroker,
    val network: S323GoalNetwork,
    private val scope: CoroutineScope,
) {
    suspend fun drain() = withTimeout(10_000) {
        while (scope.coroutineContext[Job]!!.children.any { it.isActive }) delay(10)
    }
}

internal suspend fun <T> withS323GoalRuntime(
    root: File,
    replies: List<ProviderReplayReply>,
    completionWrapper: (com.deepstudent.services.runtime.api.BusinessCompletionSource) ->
    com.deepstudent.services.runtime.api.BusinessCompletionSource = { it },
    attachments: MainGenerationAttachments = MainGenerationAttachments { _, _ -> null },
    run: suspend (S323GoalFixture, List<ProviderReplayPeer>) -> T,
): T {
    check(root.isDirectory || root.mkdirs()) { "fixture database directory unavailable" }
    val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    val migrations = MigrationSource { project.resolve(it).readBytes() }
    val peers = replies.map(::ProviderReplayPeer)
    try {
        return DatabaseFactory.openShared(root.resolve("chat.db"), SharedDatabase.CHAT_V2, migrations).use { chat ->
            DatabaseFactory.openShared(root.resolve("usage.db"), SharedDatabase.LLM_USAGE, migrations).use { usage ->
                DatabaseFactory.openLocal(root.resolve("runtime.db")).use { runtime ->
                    S323GoalNetwork(peers).use { network ->
                        val config = ProviderConfigResolver()
                        val access =
                            ProviderCallAccess({ error("unexpected credential read") }, mainProviderAdapters(network, NoopLogger, false))
                        val context = MainCompiledChatContext(SqlChatContextHistoryReader { chat }, ContextCompiler())
                        val policy = MainChatModelPolicy(FrozenModelCapabilityDirectory(), TiktokenTokenizer())
                        val ledger = SqlTaskLedger(runtime)
                        val clock = SystemWallClock
                        val broker = CapabilityBroker(ledger, ledger, SqlCapabilityEpochStore(chat), clock)
                        val tools = MainRuntimeTools(broker, 19_323, NoopLogger)
                        val loop = S318ProviderToolLoop(config, access, tools.catalog, tools.dispatcher, S318RejectingArtifacts())
                        val round = MainProviderToolRound(loop, tools)
                        val transport = MainChatGenerationTransport(
                            config,
                            access,
                            context,
                            policy,
                            attachments,
                            round,
                        )
                        val wiring = MainChatConversationRuntime.create({ chat }, { usage }, transport, NoopLogger)
                        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                        val registry = HandlerRegistry(
                            mapOf(ChatGenerationTask.KIND to wiring.handler),
                            mapOf(ChatGenerationTask.KIND to completionWrapper(wiring.completion)),
                        )
                        val supervisor = TaskSupervisor(
                            scope,
                            ledger,
                            LeaseManager(ledger, clock, "main:s323", Duration.ofSeconds(30)),
                            registry,
                            clock,
                            NoopLogger,
                        )
                        val controller =
                            RuntimeController(ledger, supervisor, TaskIdSource { TaskId.parse("task_${UUID.randomUUID()}") }, clock)
                        try {
                            seedS323(chat)
                            run(
                                S323GoalFixture(
                                    chat,
                                    wiring.ports(controller),
                                    wiring.goalPorts(controller, scope),
                                    controller,
                                    broker,
                                    network,
                                    scope,
                                ),
                                peers,
                            )
                        } finally {
                            scope.coroutineContext[Job]?.cancelAndJoin()
                        }
                    }
                }
            }
        }
    } finally {
        peers.forEach { it.close() }
    }
}

internal class S323GoalNetwork(private val peers: List<ProviderReplayPeer>) : NetworkTransport {
    private val delegate = OkHttpNetworkTransport()
    private val counter = AtomicInteger()
    val requests: Int get() = counter.get()

    override suspend fun execute(request: NetworkRequest, limits: HttpLimits) = delegate.execute(route(request), limits)

    override suspend fun streamSse(
        request: NetworkRequest,
        limits: SseLimits,
        onResponse: suspend (ResponseHead) -> Unit,
        onEvent: suspend (SseEvent) -> Unit,
    ) = delegate.streamSse(route(request), limits, onResponse, onEvent)

    private fun route(request: NetworkRequest): NetworkRequest {
        check(request.url == S323_ENDPOINT) { "unexpected provider route" }
        val peer = checkNotNull(peers.getOrNull(counter.getAndIncrement())) { "unexpected extra provider request" }
        return NetworkRequest(peer.origin + URI(request.url).rawPath, request.method, request.headers, request.body)
    }

    override fun close() = delegate.close()
}

internal const val S323_SESSION = "sess_goal"
internal const val S323_ENDPOINT = "https://s323.example.test/v1/chat/completions"

internal fun s323Model(): ChatGenerationModel {
    val route = JsonValue.parseObject(
        """{
        "vendor":{"id":"vendor","providerType":"custom","name":"host fixture","baseUrl":"https://s323.example.test/v1",
          "authMode":"none","protocol":"openai_chat_completions","headers":{}},
        "profile":{"id":"cfg_goal","vendorId":"vendor","model":"gpt-5.6","providerScope":"openai",
          "label":"goal fixture","adapter":"general","protocol":"openai_chat_completions",
          "parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},"reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
          "capabilities":{"text":true,"streaming":true,"tools":true,"images":false,"audio":false,"video":false},
          "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}}
        """.trimIndent(),
    )
    return ChatGenerationModel("gpt-5.6", "cfg_goal", route)
}

internal fun s323Text(text: String, input: Long = 3, output: Long = 4) = ProviderReplayReply.sse(
    listOf(
        """{"choices":[{"delta":{"content":"$text"}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":$input,"completion_tokens":$output,"total_tokens":${input + output}}}""",
        "[DONE]",
    ),
)

internal fun s323Tool(name: String, arguments: String, input: Long = 5, output: Long = 6): ProviderReplayReply {
    val call = JsonValue.Object.Builder().put("name", name).put("arguments", arguments).build().literal()
    return ProviderReplayReply.sse(
        listOf(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_goal","type":"function","function":$call}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":$input,"completion_tokens":$output,"total_tokens":${input + output}}}""",
            "[DONE]",
        ),
    )
}

private suspend fun seedS323(chat: SqlDatabase) {
    val at = Instant.parse("2026-12-03T00:00:00Z").toString()
    SqlChatRepository(chat).save(
        ChatConversation(
            ChatSession(S323_SESSION, "chat", at, at),
            listOf(ChatMessage("msg_user", S323_SESSION, "user", listOf("blk_user"), 1)),
            listOf(ChatBlock("blk_user", "msg_user", "content", "success", 0, BlockDetails(content = "真实用户请求"))),
        ),
    )
}
