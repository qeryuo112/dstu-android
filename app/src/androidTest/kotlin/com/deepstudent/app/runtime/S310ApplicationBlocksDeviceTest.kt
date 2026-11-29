package com.deepstudent.app.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatStreamPhase
import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.chat.api.ChatTurnIds
import com.deepstudent.platform.security.CredentialKey
import com.deepstudent.platform.security.SecretBytes
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.CredentialReference
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.VendorConfig
import com.deepstudent.services.providers.api.VendorConnection
import com.deepstudent.services.providers.api.VendorIdentity
import com.deepstudent.services.providers.api.VendorProtocolDefaults
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class S310ApplicationBlocksDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = DstuApplication.from(instrumentation.targetContext)

    @Before fun requireIsolatedApplication() {
        assertEquals("com.deepstudent.app.s2device", instrumentation.targetContext.packageName)
    }

    @Test(timeout = 60_000)
    fun runtimePersistsAlternatingBlocksWithoutDuplicatingFrames(): Unit = runBlocking {
        withPeer { peer ->
            peer.enqueue(sse(chatFrames()))
            val runtime = app.runtime()
            val task = runtime.chatStreams.start(
                ChatStreamRequest(
                    peer.url("/v1/chat/completions").toString(),
                    "synthetic prompt",
                    model = "fixture-chat",
                    confirmation = fixtureModel(peer.url("/v1/chat/completions").toString(), "fixture-chat"),
                ),
            )
            val settled = withTimeout(15_000) { runtime.chatStreams.observe(task).first { it.phase != ChatStreamPhase.Running } }
            assertEquals(ChatStreamPhase.Completed, settled.phase)
            assertEquals("ababend", settled.text)
            assertNotNull(runtime.controller.snapshot(task)?.execution?.businessFactId)
            val blocks = storedBlocks(ChatTurnContract.sessionId(task))
            assertStored(blocks, expectedSegments)
            assertEquals(ChatTurnIds.of(task, 1).blockId, blocks.first().id)
            runtime.startup.recover()
            assertEquals(blocks.map(ChatBlock::id), storedBlocks(ChatTurnContract.sessionId(task)).map(ChatBlock::id))
            assertSingleRequest(peer, "/v1/chat/completions")
        }
    }

    @Test(timeout = 60_000)
    fun conversationChatCompletionsPreservesOrderAndDistinctRepetition(): Unit = runBlocking {
        assertConversation(CHAT, "siliconflow", "Qwen/Qwen2.5-7B-Instruct", chatFrames(), "/v1/chat/completions")
    }

    @Test(timeout = 60_000)
    fun conversationResponsesPreservesOrderAndDistinctRepetition(): Unit = runBlocking {
        val delta = """{"type":"response.output_text.delta","delta":"ab"}"""
        val frames = listOf(
            data("""{"type":"response.reasoning_summary_text.delta","delta":"think"}"""),
            redeliver(delta),
            data("""{"type":"response.reasoning_summary_text.delta","delta":"again"}"""),
            data("""{"type":"response.output_text.delta","delta":"end"}"""),
            data("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""),
        ).joinToString("")
        assertConversation(RESPONSES, "openai", "test-model", frames, "/v1/responses")
    }

    @Test(timeout = 60_000)
    fun conversationAnthropicPreservesOrderAndDistinctRepetition(): Unit = runBlocking {
        val key = CredentialKey.of(ANTHROPIC_REFERENCE)
        val credentials = app.security().credentials
        val secret = SecretBytes.fromBytes("s310-local-fixture".encodeToByteArray())
        try {
            credentials.put(key, secret)
        } finally {
            secret.close()
        }
        try {
            val frames = anthropicSegments() + data("""{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""") +
                data("""{"type":"message_stop"}""")
            assertConversation(ANTHROPIC, "anthropic", "claude-sonnet-4-5", frames, "/v1/messages")
        } finally {
            credentials.delete(key)
        }
    }

    @Test(timeout = 60_000)
    fun conversationGeminiPreservesOrderAndDistinctRepetition(): Unit = runBlocking {
        val frames = data(geminiPart("think", thought = true)) + redeliver(geminiPart("ab")) +
            data(geminiPart("again", thought = true)) + data(geminiPart("end", terminal = true))
        assertConversation(GEMINI, "google", "gemini-3-pro-preview", frames, "/v1beta/models/gemini-3-pro-preview:streamGenerateContent")
    }

    @Test(timeout = 60_000)
    fun truncatedConversationDoesNotPublishCompletionOrCreateRows(): Unit = runBlocking {
        withPeer { peer ->
            peer.enqueue(sse(chatFrames(terminal = false)))
            val session = newSession()
            val seen = mutableListOf<ProviderStreamEvent>()
            val result = app.runtime().providers.conversations.call(
                turn(peer, CHAT, "siliconflow", "Qwen/Qwen2.5-7B-Instruct", session),
                events = ProviderEventSink { seen += it },
            )
            assertTrue(result is ProviderResult.Failure)
            assertTrue(seen.any { it is ProviderStreamEvent.TextDelta })
            assertTrue(seen.none { it is ProviderStreamEvent.Completed })
            assertNull(app.storage().chatRepository.load(session))
            assertSingleRequest(peer, "/v1/chat/completions")
        }
    }

    @Test(timeout = 60_000)
    fun toolDeclarationReportsStopReasonWithoutWritingToolResults(): Unit = runBlocking {
        withPeer { peer ->
            val frames = data(toolDelta("{\"q\":\"", initial = true)) + data(toolDelta("ok\"}")) +
                data("""{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""") + data("[DONE]")
            peer.enqueue(sse(frames))
            val session = newSession()
            val seen = mutableListOf<ProviderStreamEvent>()
            val result = app.runtime().providers.conversations.call(
                turn(peer, CHAT, "siliconflow", "Qwen/Qwen2.5-7B-Instruct", session),
                events = ProviderEventSink { seen += it },
            )
            assertTrue(result is ProviderResult.Success)
            val terminal = seen.filterIsInstance<ProviderStreamEvent.Completed>().single()
            assertEquals(ProviderStopReason.TOOL_CALL, terminal.stopReason)
            val arguments = seen.filterIsInstance<ProviderStreamEvent.ToolCallDelta>().map { it.argumentsFragment }
            assertEquals(listOf("{\"q\":\"", "ok\"}"), arguments)
            assertNull(app.storage().chatRepository.load(session))
            assertSingleRequest(peer, "/v1/chat/completions")
        }
    }

    private suspend fun assertConversation(protocol: ProviderProtocol, provider: String, model: String, frames: String, path: String) {
        withPeer { peer ->
            peer.enqueue(sse(frames))
            val session = newSession()
            val seen = mutableListOf<ProviderStreamEvent>()
            val result = app.runtime().providers.conversations.call(
                turn(peer, protocol, provider, model, session),
                events = ProviderEventSink { seen += it },
            )
            assertTrue("unexpected provider outcome: $result", result is ProviderResult.Success)
            assertEquals("ababend", (result as ProviderResult.Success).value.text)
            assertEquals(1, seen.count { it is ProviderStreamEvent.Completed })
            assertStored(storedBlocks(session), expectedSegments)
            assertSingleRequest(peer, path)
        }
    }

    private fun turn(peer: MockWebServer, protocol: ProviderProtocol, provider: String, model: String, session: String): MainProviderTurn {
        val vendorId = "s310-$provider"
        val base = peer.url(if (protocol == GEMINI) "/v1beta" else "/v1").toString()
        val connection = if (protocol == ANTHROPIC) {
            VendorConnection(base, AuthMode.X_API_KEY, CredentialReference(ANTHROPIC_REFERENCE))
        } else {
            VendorConnection(base, AuthMode.NONE)
        }
        val vendor = VendorConfig(
            VendorIdentity(vendorId, provider, provider),
            connection,
            VendorProtocolDefaults(protocol = protocol, supportsOpenaiResponses = protocol == RESPONSES),
        )
        val selection = ProviderSelection(vendor, ModelProfile("s310-profile-$provider", vendorId, model), explicitProtocol = protocol)
        return MainProviderTurn(
            selection,
            session,
            ProviderMessage(ProviderRole.USER, "synthetic prompt"),
            confirmation = fixtureModel(selection),
        )
    }

    private suspend fun storedBlocks(session: String): List<ChatBlock> {
        val conversation = checkNotNull(app.storage().chatRepository.load(session))
        val assistant = conversation.messages.single { it.role == "assistant" }
        val blocks = conversation.blocks.filter { it.messageId == assistant.id }.sortedBy { it.blockIndex }
        assertEquals(blocks.map(ChatBlock::id), assistant.blockIds)
        return blocks
    }

    private fun assertStored(blocks: List<ChatBlock>, expected: List<Pair<String, String>>) {
        assertEquals(expected, blocks.map { it.type to it.details.content })
        assertEquals(expected.indices.map(Int::toLong), blocks.map(ChatBlock::blockIndex))
        assertEquals(blocks.size, blocks.map(ChatBlock::id).distinct().size)
        assertTrue(blocks.all { it.status == "success" && it.details.toolOutput == null && it.details.toolInput == null })
    }

    private fun assertSingleRequest(peer: MockWebServer, path: String) {
        assertEquals(path, checkNotNull(peer.takeRequest(5, TimeUnit.SECONDS)).path?.substringBefore('?'))
        assertEquals(1, peer.requestCount)
    }

    private suspend fun withPeer(run: suspend (MockWebServer) -> Unit) {
        MockWebServer().use { peer ->
            peer.start(InetAddress.getByName("127.0.0.1"), 0)
            run(peer)
        }
    }

    private companion object {
        val CHAT = ProviderProtocol.OPENAI_CHAT_COMPLETIONS
        val RESPONSES = ProviderProtocol.OPENAI_RESPONSES
        val ANTHROPIC = ProviderProtocol.ANTHROPIC_MESSAGES
        val GEMINI = ProviderProtocol.GOOGLE_GENERATE_CONTENT
        const val ANTHROPIC_REFERENCE = "provider.chat.s310-tablet-synthetic"
        val expectedSegments = listOf("thinking" to "think", "content" to "abab", "thinking" to "again", "content" to "end")

        fun newSession() = "sess_s310_${UUID.randomUUID()}"
        fun sse(body: String) = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)
        fun data(payload: String) = "data: $payload\n\n"
        fun redeliver(payload: String) = "id: s310-1\n${data(payload)}id: s310-1\n${data(payload)}${data(payload)}"

        fun chatFrames(terminal: Boolean = true): String {
            val delta = """{"choices":[{"delta":{"content":"ab"}}]}"""
            return data("""{"choices":[{"delta":{"reasoning_content":"think"}}]}""") + redeliver(delta) +
                data("""{"choices":[{"delta":{"reasoning_content":"again"}}]}""") +
                data("""{"choices":[{"delta":{"content":"end"}}]}""") +
                if (terminal) data("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""") + data("[DONE]") else ""
        }

        fun anthropicSegments(): String = anthPart(0, "think", thinking = true) + anthPart(1, "ab", repeated = true) +
            anthPart(2, "again", thinking = true) + anthPart(3, "end")

        fun toolDelta(fragment: String, initial: Boolean = false): String {
            val args = JsonValue.text(fragment).literal()
            val identity = if (initial) "\"id\":\"call_s310\",\"type\":\"function\"," else ""
            val name = if (initial) "\"name\":\"fixture_tool\"," else ""
            return """{"choices":[{"delta":{"tool_calls":[{"index":0,$identity"function":{$name"arguments":$args}}]}}]}"""
        }

        fun anthPart(index: Int, value: String, thinking: Boolean = false, repeated: Boolean = false): String {
            val kind = if (thinking) "thinking" else "text"
            val delta = """{"type":"content_block_delta","index":$index,"delta":{"type":"${kind}_delta","$kind":"$value"}}"""
            return data("""{"type":"content_block_start","index":$index,"content_block":{"type":"$kind","$kind":""}}""") +
                (if (repeated) redeliver(delta) else data(delta)) + data("""{"type":"content_block_stop","index":$index}""")
        }

        fun geminiPart(text: String, thought: Boolean = false, terminal: Boolean = false): String {
            val marker = if (thought) ",\"thought\":true" else ""
            val finish = if (terminal) ",\"finishReason\":\"STOP\"" else ""
            return """{"candidates":[{"content":{"parts":[{"text":"$text"$marker}]}$finish}]}"""
        }
    }
}
