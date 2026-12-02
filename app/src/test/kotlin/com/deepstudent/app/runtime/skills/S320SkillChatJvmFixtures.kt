package com.deepstudent.app.runtime.skills

import com.deepstudent.app.runtime.MainChatConversationRuntime
import com.deepstudent.app.runtime.MainChatGenerationTransport
import com.deepstudent.app.runtime.MainChatModelPolicy
import com.deepstudent.app.runtime.MainCompiledChatContext
import com.deepstudent.app.runtime.MainGenerationAttachments
import com.deepstudent.app.runtime.ProviderReplayNetwork
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.runtime.mainProviderAdapters
import com.deepstudent.app.runtime.tools.MainProviderToolRound
import com.deepstudent.app.runtime.tools.MainRuntimeTools
import com.deepstudent.app.runtime.tools.S318LoopFrames
import com.deepstudent.app.runtime.tools.S318ProviderToolLoop
import com.deepstudent.app.runtime.tools.S318RejectingArtifacts
import com.deepstudent.app.runtime.tools.expectedAdvertisedTools
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.backend.TiktokenTokenizer
import com.deepstudent.services.runtime.api.RuntimeState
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val S320_PROMPT = "Synthetic skill question"
private const val ORIGIN = "https://s320-formal.example.test"
private const val ENDPOINT = "$ORIGIN/v1/chat/completions"

internal suspend fun <T> withS320JvmChat(root: File, turnSource: MainChatTurnSource, run: suspend S320JvmChat.() -> T): T {
    val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    val migrations = MigrationSource { project.resolve(it).readBytes() }
    fun open(kind: SharedDatabase) = DatabaseFactory.openShared(root.resolve("${kind.id}.db"), kind, migrations)
    return open(SharedDatabase.CHAT_V2).use { chat ->
        open(SharedDatabase.LLM_USAGE).use { usage ->
            DatabaseFactory.openLocal(root.resolve("s320-runtime.db")).use { runtime ->
                runWithS320Transport(chat, usage, runtime, turnSource, run)
            }
        }
    }
}

private suspend fun <T> runWithS320Transport(
    chat: SqlDatabase,
    usage: SqlDatabase,
    runtime: SqlDatabase,
    source: MainChatTurnSource,
    run: suspend S320JvmChat.() -> T,
): T {
    val peers = ConcurrentHashMap<String, ProviderReplayPeer>()
    return ProviderReplayNetwork(peers, OkHttpNetworkTransport()).use { network ->
        val ledger = SqlTaskLedger(runtime)
        val clock = SystemWallClock
        val broker = CapabilityBroker(ledger, ledger, SqlCapabilityEpochStore(chat), clock)
        val tools = MainRuntimeTools(broker, 19_320, NoopLogger)
        val wiring = MainChatConversationRuntime.create({ chat }, { usage }, s320Transport(chat, tools, source, network), NoopLogger)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val registry =
            HandlerRegistry(mapOf(ChatGenerationTask.KIND to wiring.handler), mapOf(ChatGenerationTask.KIND to wiring.completion))
        val supervisor =
            TaskSupervisor(scope, ledger, LeaseManager(ledger, clock, "main:s320", Duration.ofSeconds(30)), registry, clock, NoopLogger)
        val controller = RuntimeController(ledger, supervisor, TaskIdSource { TaskId.parse("task_${UUID.randomUUID()}") }, clock)
        try {
            S320JvmChat(chat, controller, wiring.ports(controller), network, peers).run()
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}

private fun s320Transport(
    chat: SqlDatabase,
    tools: MainRuntimeTools,
    source: MainChatTurnSource,
    network: ProviderReplayNetwork,
): MainChatGenerationTransport {
    val config = ProviderConfigResolver()
    val access =
        ProviderCallAccess({ error("synthetic loopback does not use credentials") }, mainProviderAdapters(network, NoopLogger, false))
    val loop = S318ProviderToolLoop(config, access, tools.catalog, tools.dispatcher, S318RejectingArtifacts())
    return MainChatGenerationTransport(
        config,
        access,
        MainCompiledChatContext(SqlChatContextHistoryReader { chat }, ContextCompiler()),
        MainChatModelPolicy(FrozenModelCapabilityDirectory(), TiktokenTokenizer()),
        MainGenerationAttachments { _, _ -> null },
        MainProviderToolRound(loop, tools, source),
    )
}

internal class S320JvmChat(
    private val chat: SqlDatabase,
    private val controller: RuntimeController,
    private val ports: ChatConversationPorts,
    private val network: ProviderReplayNetwork,
    private val peers: MutableMap<String, ProviderReplayPeer>,
) {
    val repository = SqlChatRepository(chat)
    val requests: Int get() = network.requests

    suspend fun seed(sessionId: String) {
        val now = Instant.now().toString()
        repository.save(ChatConversation(ChatSession(sessionId, "general_chat", now, now), emptyList(), emptyList()))
    }

    fun markDeleted(sessionId: String) {
        chat.execute(
            "UPDATE chat_v2_sessions SET deleted_at=? WHERE id=?",
            listOf(SqlValue.Text(Instant.now().toString()), SqlValue.Text(sessionId)),
        )
    }

    suspend fun userTextInHistory(sessionId: String): String? {
        val conversation = ports.history.snapshot(sessionId)?.conversation ?: return null
        val user = conversation.messages.lastOrNull { it.role == "user" } ?: return null
        return conversation.blocks.single { it.messageId == user.id && it.type == "content" }.details.content
    }

    suspend fun send(sessionId: String): S320JvmRequest = withPeer { peer ->
        assertEquals(RuntimeState.COMPLETED, submit(sessionId))
        val capture = peer.captured()
        assertEquals("POST", capture.method)
        assertEquals("/v1/chat/completions", capture.path)
        assertFalse(capture.headers.containsKey("authorization"))
        val body = JsonValue.parseObject(capture.body)
        assertEquals(expectedAdvertisedTools(), body["tools"])
        S320JvmRequest(body)
    }

    suspend fun attempt(sessionId: String): RuntimeState = withPeer { submit(sessionId) }

    private suspend fun <T> withPeer(run: suspend (ProviderReplayPeer) -> T): T =
        ProviderReplayPeer(ProviderReplayReply.sse(S318LoopFrames.stop())).use { peer ->
            check(peers.put(ENDPOINT, peer) == null)
            try {
                run(peer)
            } finally {
                peers.remove(ENDPOINT, peer)
            }
        }

    private suspend fun submit(sessionId: String): RuntimeState {
        val request = ChatGenerationRequest(
            "s320-${UUID.randomUUID()}",
            sessionId,
            null,
            ChatGenerationIntent.Send(S320_PROMPT),
            listOf(s320Model()),
        )
        val task = ports.generation.submit(request).taskId
        return withTimeout(15_000) {
            var state = checkNotNull(controller.snapshot(task)).state
            while (!state.terminal) {
                delay(15)
                state = checkNotNull(controller.snapshot(task)).state
            }
            state
        }
    }
}

internal class S320JvmRequest(private val body: JsonValue.Object) {
    val userText get() = content("user")
    val systemText get() = content("system")
    val tools get() = body["tools"]

    private fun content(role: String): String = (body["messages"] as JsonValue.Array).values.map { it as JsonValue.Object }
        .last { it["role"] == JsonValue.text(role) }.let { (it["content"] as JsonValue.Text).value }
}

private fun s320Model(): ChatGenerationModel {
    val name = "gpt-4o-mini"
    val config = "cfg_s320_formal"
    val route = JsonValue.parseObject(
        """{
            "vendor":{"id":"vendor","providerType":"custom","name":"S320 synthetic fixture","baseUrl":"$ORIGIN/v1","authMode":"none",
                "protocol":"openai_chat_completions","headers":{}},
            "profile":{"id":"$config","vendorId":"vendor","model":"$name","label":"$name","adapter":"general",
                "protocol":"openai_chat_completions","parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},
                "reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
                "capabilities":{"text":true,"streaming":true,"tools":true,"images":false,"audio":false,"video":false},
                "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}
        }""",
    )
    return ChatGenerationModel(name, config, route, confirmation = ChatModelConfirmation("$ORIGIN/v1", name, 16_384))
}
