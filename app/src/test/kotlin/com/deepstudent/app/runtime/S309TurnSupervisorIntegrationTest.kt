package com.deepstudent.app.runtime

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.chat.api.ChatTurnRequest
import com.deepstudent.features.chat.backend.application.ChatTurnHandler
import com.deepstudent.features.chat.backend.application.ChatTurnPipeline
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.data.NetworkChatStream
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatTurnStore
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.runtime.data.SqlTaskLedger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Duration

class S309TurnSupervisorIntegrationTest {
    private val root = Files.createTempDirectory("s309-turn-supervisor").toFile()
    private val chatFile = File(root, "chat_v2.db")
    private val runtimeFile = File(root, "runtime.db")
    private val project = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun identifiedDirectProviderSettlesAsInterrupted(): Unit = runBlocking {
        verifyInterrupted(model = "fixture-chat", path = "/v1/chat/completions")
    }

    @Test fun legacyDirectStreamSettlesAsInterrupted(): Unit = runBlocking {
        verifyInterrupted(model = null, path = "/v1")
    }

    private suspend fun verifyInterrupted(model: String?, path: String) {
        val task = TaskId.parse("task_s309_live_disconnect")
        val request = ChatTurnRequest(task, 1, ChatTurnContract.sessionId(task), BASE, "synthetic stream", model)
        ProviderReplayPeer(ProviderReplayReply.sse(listOf(FRAME))).use { peer ->
            ProviderReplayNetwork("https://stream.example.test$path", peer, OkHttpNetworkTransport()).use { network ->
                runTurn(request, network)
                assertEquals(1, network.requests)
                assertEquals(path, peer.captured().path)
            }
        }
        DatabaseFactory.openLocal(runtimeFile).use { database ->
            val settled = checkNotNull(SqlTaskLedger(database).snapshot(task))
            assertEquals(RuntimeState.INTERRUPTED, settled.state)
            assertNull(settled.execution.businessFactId)
            assertNull(settled.execution.error)
        }
        DatabaseFactory.openShared(chatFile, SharedDatabase.CHAT_V2, migrations).use { database ->
            val store = SqlChatTurnStore(database)
            val block = checkNotNull(store.loadInFlight(task, 1, request.sessionId))
            assertEquals("部分🚀", block.text)
            assertEquals("error", block.blockStatus)
            assertEquals("chat turn interrupted", block.blockError)
            assertNull(store.find(task, 1))
        }
    }

    private suspend fun runTurn(request: ChatTurnRequest, network: ProviderReplayNetwork) {
        DatabaseFactory.openShared(chatFile, SharedDatabase.CHAT_V2, migrations).use { chat ->
            val store = SqlChatTurnStore(chat)
            val transport = MainChatStreamingTransport(
                NetworkChatStream(network),
                ProviderConfigResolver(),
                { error("no credential was configured") },
                mainProviderAdapters(network, NoopLogger, allowLoopback = false),
                MainCompiledChatContext(SqlChatContextHistoryReader { chat }, ContextCompiler()),
            )
            DatabaseFactory.openLocal(runtimeFile).use { runtime ->
                val ledger = SqlTaskLedger(runtime)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val clock = SystemWallClock
                val handler = ChatTurnPipeline(transport, store)
                val registry = HandlerRegistry(mapOf(ChatTurnContract.KIND to handler), mapOf(ChatTurnContract.KIND to store))
                val leases = LeaseManager(ledger, clock, "main:s309", Duration.ofSeconds(30))
                val supervisor = TaskSupervisor(scope, ledger, leases, registry, clock, NoopLogger)
                try {
                    ledger.create(request.taskId, ChatTurnHandler.submission(request), clock.now())
                    val queued = checkNotNull(ledger.snapshot(request.taskId))
                    withTimeout(10_000) { checkNotNull(supervisor.startOwned(queued)).awaitSettlement() }
                } finally {
                    scope.coroutineContext[Job]?.cancelAndJoin()
                }
            }
        }
    }

    private companion object {
        const val BASE = "https://stream.example.test/v1"
        const val FRAME = """{"choices":[{"delta":{"content":"部分🚀"}}]}"""
    }
}
