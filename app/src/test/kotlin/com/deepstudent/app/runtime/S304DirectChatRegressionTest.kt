package com.deepstudent.app.runtime

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.chat.api.ChatStreamTransport
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.api.ChatTurnRequest
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class S304DirectChatRegressionTest {
    @Test
    fun preservedDirectTurnWireAndCompletion() = runBlocking {
        val reply = ProviderReplayReply.sse(listOf(FINISH, "[DONE]"))
        ProviderReplayPeer(reply).use { peer ->
            val events = mutableListOf<ChatTurnEvent>()
            val failure = directTurn(peer, events)
            assertNull(failure)
            assertTrue((events.first() as ChatTurnEvent.CompiledInputEstimate).tokens > 0)
            assertEquals(listOf(ChatTurnEvent.Text("part"), ChatTurnEvent.Completed), events.drop(1))
            val captured = peer.captured()
            val wire = JsonValue.parseObject(captured.body)
            assertEquals(setOf("model", "messages", "stream", "stream_options"), wire.keys().toSet())
            assertEquals(JsonValue.text("direct-test"), wire["model"])
            assertEquals(JsonValue.bool(true), wire["stream"])
            assertEquals(JsonValue.obj("include_usage" to JsonValue.bool(true)), wire["stream_options"])
            val messages = (wire["messages"] as JsonValue.Array).values.map { it as JsonValue.Object }
            assertEquals(listOf(JsonValue.text("system"), JsonValue.text("user")), messages.map { it["role"] })
            assertTrue((messages.last()["content"] as JsonValue.Text).value.startsWith("<user_query>\nlegacy prompt\n</user_query>"))
            assertNull(captured.headers["authorization"])
        }
    }

    @Test
    fun directTurnClosesAnOpenPeerAtDone() = runBlocking {
        ProviderReplayPeer(ProviderReplayReply.sse(listOf(FINISH, "[DONE]"), keepOpen = true)).use { peer ->
            val events = mutableListOf<ChatTurnEvent>()
            assertNull(directTurn(peer, events))
            assertTrue((events.first() as ChatTurnEvent.CompiledInputEstimate).tokens > 0)
            assertEquals(listOf(ChatTurnEvent.Text("part"), ChatTurnEvent.Completed), events.drop(1))
            assertTrue(peer.disconnected())
        }
    }

    @Test
    fun directTurnDoesNotTreatMissingDoneAsCompletion() = runBlocking {
        ProviderReplayPeer(ProviderReplayReply.sse(listOf(FINISH))).use { peer ->
            val events = mutableListOf<ChatTurnEvent>()
            val failure = directTurn(peer, events) as RuntimeTaskInterruptedException
            assertNull(failure.cause)
            assertTrue((events.first() as ChatTurnEvent.CompiledInputEstimate).tokens > 0)
            assertEquals(listOf(ChatTurnEvent.Text("part")), events.drop(1))
        }
    }

    private suspend fun directTurn(peer: ProviderReplayPeer, events: MutableList<ChatTurnEvent>): Throwable? = withTimeout(5_000) {
        ProviderReplayNetwork("$BASE/chat/completions", peer, OkHttpNetworkTransport()).use { network ->
            val task = TaskId.parse("task_s304_direct")
            val request = ChatTurnRequest(task, 1, ChatTurnContract.sessionId(task), BASE, "legacy prompt", model = "direct-test")
            val transport = MainChatStreamingTransport(
                legacy = ChatStreamTransport { _, _ -> error("not the raw SSE route") },
                providers = ProviderConfigResolver(),
                credentials = { error("no credential was configured") },
                adapters = mainProviderAdapters(network, NoopLogger, allowLoopback = false),
                context = MainCompiledChatContext({ null }, ContextCompiler()),
            )
            runCatching { transport.collect(request) { events += it } }.exceptionOrNull()
        }
    }

    private companion object {
        const val BASE = "https://legacy.example.test/v1"
        const val FINISH = """{"choices":[{"delta":{"content":"part"},"finish_reason":"stop"}]}"""
    }
}
