package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.execution.ShellRouter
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
import com.deepstudent.app.runtime.tools.MainProviderToolRound
import com.deepstudent.app.runtime.tools.MainRuntimeTools
import com.deepstudent.app.runtime.tools.S317CapabilityFixture
import com.deepstudent.app.runtime.tools.S318ProviderToolLoop
import com.deepstudent.app.runtime.tools.S318RecordingLogger
import com.deepstudent.app.runtime.tools.S318RejectingArtifacts
import com.deepstudent.app.runtime.tools.S318RouteGuardTransport
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.application.tools.ToolArtifactSink
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.services.execution.api.ExecutionOutput
import com.deepstudent.services.execution.api.PreparedShell
import com.deepstudent.services.execution.api.ShellAdapter
import com.deepstudent.services.execution.api.ShellCommand
import com.deepstudent.services.execution.api.ShellReceipt
import com.deepstudent.services.execution.api.ShellResult
import com.deepstudent.services.execution.api.ShellScope
import com.deepstudent.services.execution.api.ShellTarget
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
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

internal class S326ShellChatFixture(
    root: File,
    routes: Map<ShellTarget, ShellAdapter>,
    vararg replies: List<String>,
    artifacts: ToolArtifactSink = S318RejectingArtifacts(),
    compose: (MainChatTurnSource, Logger) -> MainChatTurnSource = { source, _ -> source },
) : AutoCloseable {
    private val base = S317CapabilityFixture(root, confirmationMillis = 25_000)
    private val usage = DatabaseFactory.openShared(root.resolve("usage.db"), SharedDatabase.LLM_USAGE, migrations)
    private val peers = replies.map { ProviderReplayPeer(ProviderReplayReply.sse(it)) }
    private val network = S318RouteGuardTransport(peers)
    private val repository = SqlChatRepository(base.chat)
    private val job = SupervisorJob()
    val logger = S318RecordingLogger()
    val broker get() = base.broker
    val ledger get() = base.ledger
    val attempts get() = network.attempts
    val tools = MainRuntimeTools(broker, S326_OWNER_UID, logger)
    private val conversation = createConversation(ShellRouter(routes), artifacts, compose)
    val controller = createController()
    private val generation = conversation.ports(controller).generation

    suspend fun submit(session: String = SESSION): TaskId {
        val now = Instant.now().toString()
        repository.save(ChatConversation(ChatSession(session, "general_chat", now, now), emptyList(), emptyList()))
        return generation.submit(
            ChatGenerationRequest("s326-input", session, null, ChatGenerationIntent.Send("Synthetic command"), listOf(model())),
        ).taskId
    }

    suspend fun request(index: Int): JsonValue.Object = JsonValue.parseObject(peers[index].captured().body)

    suspend fun ticket(task: TaskId, after: CapabilityAddress? = null) = withTimeout(8_000) {
        broker.pending().first { rows -> rows.any { it.address.task.taskId == task && it.address != after } }
            .single { it.address.task.taskId == task && it.address != after }
    }

    suspend fun terminal(task: TaskId) = withTimeout(10_000) {
        checkNotNull(controller.observeSnapshots(task).first { it?.state?.terminal == true && it.ownership.ownerId == null })
    }

    suspend fun cancel(task: TaskId) = generation.cancel(task)

    suspend fun toolBlocks(session: String = SESSION) = checkNotNull(repository.load(session)).blocks.filter { it.type == "mcp_tool" }

    private fun createConversation(
        router: ShellRouter,
        artifacts: ToolArtifactSink,
        compose: (MainChatTurnSource, Logger) -> MainChatTurnSource,
    ): MainChatConversationRuntime {
        val config = ProviderConfigResolver()
        val access = ProviderCallAccess({ error("synthetic replay has no credentials") }, mainProviderAdapters(network, logger, false))
        val loop = S318ProviderToolLoop(config, access, tools.catalog, tools.dispatcher, artifacts, logger = logger)
        val baseSource = MainChatTurnSource { _, _ -> MainChatTurnFeatures(projectInstructions = "Synthetic project instructions") }
        val transport = MainChatGenerationTransport(
            config,
            access,
            MainCompiledChatContext(SqlChatContextHistoryReader { base.chat }, ContextCompiler()),
            MainChatModelPolicy(FrozenModelCapabilityDirectory(), TiktokenTokenizer()),
            MainGenerationAttachments { _, _ -> null },
            MainProviderToolRound(loop, tools, compose(MainShellTurnSource(baseSource, router, logger), logger)),
        )
        return MainChatConversationRuntime.create({ base.chat }, { usage }, transport, logger)
    }

    private fun createController(): RuntimeController {
        val registry = HandlerRegistry(
            mapOf(ChatGenerationTask.KIND to conversation.handler),
            mapOf(ChatGenerationTask.KIND to conversation.completion),
        )
        val lease = LeaseManager(ledger, base.clock, "main:s326-shell", Duration.ofSeconds(30))
        val supervisor = TaskSupervisor(CoroutineScope(job + Dispatchers.Default), ledger, lease, registry, base.clock, logger)
        return RuntimeController(ledger, supervisor, TaskIdSource { base.taskId }, base.clock)
    }

    private fun model(): ChatGenerationModel {
        val baseUrl = S318RouteGuardTransport.EXPECTED_URL.substringBeforeLast("/chat/completions")
        val route = JsonValue.parseObject(
            """{
                "vendor":{"id":"vendor","providerType":"custom","name":"synthetic shell fixture","baseUrl":"$baseUrl","authMode":"none",
                    "protocol":"openai_chat_completions","headers":{}},
                "profile":{"id":"cfg_s326","vendorId":"vendor","model":"gpt-4o-mini","label":"Synthetic","adapter":"general",
                    "protocol":"openai_chat_completions","parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},
                    "reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
                    "capabilities":{"text":true,"streaming":true,"tools":true,"images":false,"audio":false,"video":false},
                    "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}
            }""",
        )
        return ChatGenerationModel("gpt-4o-mini", "cfg_s326", route, confirmation = ChatModelConfirmation(baseUrl, "gpt-4o-mini", 16_384))
    }

    override fun close() {
        runBlocking { job.cancelAndJoin() }
        network.close()
        peers.forEach(ProviderReplayPeer::close)
        usage.close()
        base.close()
    }

    private companion object {
        const val SESSION = "sess_s326_host"
        val migrations = MigrationSource { path ->
            val root = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
                .first { it.resolve("config/schema/final-lock.json").isFile }
            root.resolve(path).readBytes()
        }
    }
}

internal class S326ReplayShell(
    initialScope: ShellScope,
    initialVersion: String = "",
    private val reply: suspend (ShellScope) -> ShellResult = { scope ->
        ShellResult.Exited(ShellReceipt(scope.uid, 7, ExecutionOutput("s326", "", false, false), 4))
    },
) : ShellAdapter {
    @Volatile var scope = initialScope

    @Volatile var version = initialVersion
    val runs = AtomicInteger()

    override suspend fun prepare(command: ShellCommand): PreparedShell {
        val captured = scope
        check(command.target == captured.target)
        val capturedVersion = version
        return object : PreparedShell {
            override val scope = captured
            override val authorizationVersion = capturedVersion

            override suspend fun run(taskId: String): ShellResult {
                check(command.text == S326_COMMAND) { "only the benign scenario may be executed" }
                runs.incrementAndGet()
                return reply(captured)
            }
        }
    }
}

internal const val S326_COMMAND = "printf s326; exit 7"
internal const val S326_OWNER_UID = 10_326
internal const val S326_LINUX = "builtin-linux_execute"
internal const val S326_SHIZUKU = "builtin-shizuku_execute"
