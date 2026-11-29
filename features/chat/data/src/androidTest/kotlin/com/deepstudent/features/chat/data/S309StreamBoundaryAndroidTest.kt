package com.deepstudent.features.chat.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.backend.application.ChatTurnPhase
import com.deepstudent.features.chat.backend.application.ChatTurnPipeline
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class S309StreamBoundaryAndroidTest {
    @Test
    fun fragmentedUnicodeAndMultilineFramesReachTheCommittedReply(): Unit = runBlocking {
        val start = "\uFEFF: heartbeat\r\n\r\nevent: heartbeat\ndata:\n\n$FIRST"
        val repeat = "data: {\"delta\":\"复\"}\n\n"
        val response = sse(start + repeat + repeat + DONE).throttleBody(1, 2, TimeUnit.MILLISECONDS)
        val result = exercise(response)
        assertNull(result.failure)
        assertEquals(ChatTurnPhase.COMPLETED, result.phase)
        assertEquals("中🚀复复", result.text)
        assertEquals("success", result.status)
        assertEquals(RuntimeState.COMPLETED, result.factState)
    }

    @Test
    fun malformedFrameDoesNotRollBackThePreviousFrameOrLookInterrupted(): Unit = runBlocking {
        val bytes = Buffer().writeUtf8(FIRST + "data: ").writeByte(0xff).writeUtf8("\n\n")
        val result = exercise(sse("").setBody(bytes))
        assertNotNull(result.failure)
        assertEquals(ChatTurnPhase.FAILED, result.phase)
        assertEquals("中🚀", result.text)
        assertEquals("error", result.status)
        assertEquals(RuntimeState.FAILED, result.factState)
    }

    @Test
    fun emptyFrameBoundaryWithoutDoneIsNotASuccessfulTurn(): Unit = runBlocking {
        assertInterrupted(exercise(sse(FIRST)))
    }

    @Test
    fun brokenResponseBodyOnlyCommitsTheClosedFrame(): Unit = runBlocking {
        val response = sse(FIRST + "data: " + "x".repeat(4096))
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        assertInterrupted(exercise(response))
    }

    private suspend fun exercise(response: MockResponse): Settled {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "s309_").toFile()
        val path = File(directory, "chat_v2.db")
        val migrations = BundledMigrationSource(context)
        var phase: ChatTurnPhase? = null
        val failure = DatabaseFactory.openShared(path, SharedDatabase.CHAT_V2, migrations).use { database ->
            MockWebServer().use { peer ->
                peer.start(InetAddress.getByName("127.0.0.1"), 0)
                peer.enqueue(response)
                OkHttpNetworkTransport().use { network ->
                    val stream = NetworkChatStream(network, allowLoopback = true)
                    val pipeline = ChatTurnPipeline(
                        transport = { request, sink ->
                            stream.collect(ChatStreamRequest(request.endpoint, request.prompt)) { sink.emit(ChatTurnEvent.Text(it)) }
                            sink.emit(ChatTurnEvent.Completed)
                        },
                        writes = SqlChatTurnStore(database),
                        observer = { phase = it.phase },
                    )
                    runCatching { withTimeout(10_000) { pipeline.execute(TurnContext, payload(peer)) } }.exceptionOrNull()
                }.also { failure ->
                    if (peer.requestCount != 1) {
                        throw AssertionError("expected exactly one loopback request; got ${peer.requestCount}", failure)
                    }
                }
            }
        }
        return DatabaseFactory.openShared(path, SharedDatabase.CHAT_V2, migrations).use { database ->
            val store = SqlChatTurnStore(database)
            val session = ChatTurnContract.sessionId(TurnContext.taskId)
            val partial = checkNotNull(store.loadInFlight(TurnContext.taskId, TurnContext.generation, session))
            val fact = store.find(TurnContext.taskId, TurnContext.generation)
            Settled(failure, phase, partial.text, partial.blockStatus, partial.blockError, fact?.state)
        }
    }

    private fun payload(peer: MockWebServer) = JsonValue.Object.Builder()
        .put("endpoint", "http://127.0.0.1:${peer.port}/stream")
        .put("prompt", "synthetic SSE replay")
        .build()

    private fun assertInterrupted(result: Settled) {
        assertNotNull(result.failure)
        assertEquals(ChatTurnPhase.INTERRUPTED, result.phase)
        assertEquals("中🚀", result.text)
        assertEquals("error", result.status)
        assertEquals("chat turn interrupted", result.error)
        assertNull(result.factState)
    }

    private data class Settled(
        val failure: Throwable?,
        val phase: ChatTurnPhase?,
        val text: String,
        val status: String,
        val error: String?,
        val factState: RuntimeState?,
    )

    private object TurnContext : RuntimeTaskContext {
        override val taskId = TaskId.parse("task_s309_stream_boundary")
        override val generation = 1L
        override suspend fun checkpoint(value: JsonValue?) = Unit
        override suspend fun transition(state: RuntimeState) = Unit
        override suspend fun renewLease() = Unit
    }

    private companion object {
        const val FIRST = "ignored: field\r\ndata: {\r\ndata: \"delta\":\"中🚀\"}\r\n\r\n"
        const val DONE = "data:[DONE]\n\n"

        fun sse(body: String) = MockResponse().setHeader("Content-Type", "text/event-stream; charset=utf-8").setBody(body)
    }
}
