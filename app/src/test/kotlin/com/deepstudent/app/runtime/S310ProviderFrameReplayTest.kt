package com.deepstudent.app.runtime

import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.backend.application.AssistantBlockKind
import com.deepstudent.features.chat.backend.application.AssistantTurnSnapshot
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderCredential
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamResult
import com.deepstudent.services.providers.api.ProviderTool
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class S310ProviderFrameReplayTest {
    private val root = Files.createTempDirectory("s310-replay").toFile()
    private val project = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun chatCompletionsReplayedFrameDoesNotRepeatAnyOfItsDeltas(): Unit = runBlocking {
        val fixture = S304ProviderFixture.case("qwen")
        val replay = assertRedelivery(
            ProviderReplayReply.sse(fixture.frames),
            ReplayTarget(fixture.selection(), fixture.url, S304ProviderFixture.messages(fixture), S304ProviderFixture.tools(fixture)),
        )
        val kinds = replay.snapshot.blocks.map { it.kind }
        assertEquals(
            listOf(AssistantBlockKind.THINKING, AssistantBlockKind.CONTENT, AssistantBlockKind.TOOL, AssistantBlockKind.CONTENT),
            kinds,
        )
        assertEquals("""{"q":"🧪"}""", replay.snapshot.blocks[2].tool?.arguments)
    }

    @Test fun inheritedAndReusedCursorsDoNotDiscardNewContent(): Unit = runBlocking {
        val fixture = S304ProviderFixture.case("qwen")
        val one = """data: {"choices":[{"delta":{"content":"复"}}]}"""
        val new = """data: {"choices":[{"delta":{"content":"新"}}]}"""
        val body = "id: cursor-1\n$one\n\n$one\n\nid: cursor-1\n$new\n\nid: cursor-1\n$new\n\ndata: [DONE]\n\n"
        val replay = collect(
            ProviderReplayReply(200, "text/event-stream", body),
            ReplayTarget(fixture.selection(), fixture.url, S304ProviderFixture.messages(fixture), S304ProviderFixture.tools(fixture)),
        )
        assertEquals("复复新", replay.result.text)
        assertEquals("复复新", replay.blocks.single().details.content)
        assertEquals(listOf("复", "复", "新"), replay.events.filterIsInstance<ProviderStreamEvent.TextDelta>().map { it.text })
    }

    @Test fun responsesKeepsLegitimateRepeatedTextAndSkipsFramesByExplicitId(): Unit = runBlocking {
        val fixture = S305ReplayFixture.case("openai")
        val target = ReplayTarget(fixture.selection(), fixture.endpoint, fixture.messages, fixture.tools)
        val replay = assertRedelivery(fixture.reply(), target.copy(token = S305ReplayFixture.token, sessionId = fixture.session))
        assertEquals(listOf("哈", "哈"), replay.events.filterIsInstance<ProviderStreamEvent.TextDelta>().map { it.text })
        assertEquals("""{"q":"🧪"}""", replay.snapshot.blocks.single { it.kind == AssistantBlockKind.TOOL }.tool?.arguments)
    }

    @Test fun anthropicDoesNotReapplyToolOrUsageFrames(): Unit = runBlocking {
        val fixture = S306ReplayFixture.case("stream-complete-thinking-tool")
        val target = ReplayTarget(fixture.selection(), fixture.goldenUrl, fixture.messages, fixture.tools, S306ReplayFixture.token)
        val replay = assertRedelivery(fixture.reply(), target)
        assertEquals("""{"q":"北京"}""", replay.snapshot.blocks.single { it.kind == AssistantBlockKind.TOOL }.tool?.arguments)
    }

    @Test fun geminiKeepsNewPartsAndUsageAfterAnExactRedelivery(): Unit = runBlocking {
        val fixture = S307ReplayFixture.case("google-basic-thinking")
        val target = ReplayTarget(
            fixture.selection(),
            fixture.requestUrl,
            fixture.providerMessages(),
            fixture.tools,
            S307ReplayFixture.token,
        )
        assertRedelivery(fixture.reply(), target)
    }

    @Test fun geminiUpdatesAFullArgumentSnapshotWithoutCreatingAnotherBlock(): Unit = runBlocking {
        val fixture = S307ReplayFixture.case("google-images-tools")
        val target = ReplayTarget(
            fixture.selection(),
            fixture.requestUrl,
            fixture.providerMessages(),
            fixture.tools,
            S307ReplayFixture.token,
        )
        val replay = collect(redelivered(fixture.reply()), target)
        val blocks = replay.snapshot.blocks.filter { it.kind == AssistantBlockKind.TOOL }
        assertEquals(3, blocks.size)
        assertEquals("""{"first":1,"retried":true}""", blocks.single { it.tool?.toolCallId == "fc-native-1" }.tool?.arguments)
        assertTrue(replay.blocks.isEmpty())
    }

    private suspend fun assertRedelivery(original: ProviderReplayReply, target: ReplayTarget): Replay {
        val baseline = collect(original, target)
        val replay = collect(redelivered(original), target)
        assertEquals(baseline, replay)
        assertTrue(replay.events.last() is ProviderStreamEvent.Completed)
        val content = replay.snapshot.blocks.filter { it.kind == AssistantBlockKind.CONTENT }.joinToString("") { it.text }
        assertEquals(replay.result.text, content)
        assertEquals(replay.snapshot.blocks.indices.toList(), replay.snapshot.blocks.map { it.order })
        assertEquals(replay.snapshot.blocks.size, replay.snapshot.blocks.map { it.blockId }.toSet().size)
        assertSharedRoundTrip(replay.blocks)
        return replay
    }

    private suspend fun collect(reply: ProviderReplayReply, target: ReplayTarget): Replay = ProviderReplayPeer(reply).use { peer ->
        ProviderReplayNetwork(target.endpoint, peer, OkHttpNetworkTransport()).use { network ->
            val seen = mutableListOf<ProviderStreamEvent>()
            val capture = MainAssistantBlockCapture(MESSAGE_ID, 3)
            val access = ProviderCallAccess(
                credentials = { ProviderResult.Success(ProviderCredential.fromBytes(target.token.encodeToByteArray())) },
                adapters = mainProviderAdapters(network, NoopLogger, allowLoopback = false),
            )
            val result = withTimeout(10_000) {
                ProviderConfigResolver().call(
                    target.selection,
                    target.messages,
                    target.tools,
                    target.sessionId,
                    access = access,
                    events = { event ->
                        capture.accept(event)
                        seen.add(event)
                    },
                )
            }
            assertTrue("fixture did not complete: $result", result is ProviderResult.Success)
            assertEquals(1, network.requests)
            Replay((result as ProviderResult.Success).value, seen, capture.snapshot(), capture.completedBlocks())
        }
    }

    private fun redelivered(reply: ProviderReplayReply): ProviderReplayReply {
        val body = reply.body.split("\n\n").filter(String::isNotEmpty).mapIndexed { index, event ->
            // Unlabelled frames inherit a cursor but are still ordinary deltas, not duplicates.
            if (index % 3 == 1) "$event\n\n" else "id: frame-$index\n$event\n\nid: frame-$index\n$event\n\n"
        }.joinToString("")
        return ProviderReplayReply(reply.status, reply.contentType, body, reply.keepOpen)
    }

    private suspend fun assertSharedRoundTrip(blocks: List<ChatBlock>) {
        val file = File(root, "chat_v2.db")
        val session = ChatSession(SESSION_ID, "general_chat", TIMESTAMP, TIMESTAMP)
        val ids = blocks.map { it.id }
        val message = ChatMessage(MESSAGE_ID, SESSION_ID, "assistant", ids, 1L)
        val conversation = ChatConversation(session, listOf(message), blocks)
        DatabaseFactory.openShared(file, SharedDatabase.CHAT_V2, migrations).use { database ->
            val repository = SqlChatRepository(database)
            repeat(2) { repository.save(conversation) }
        }
        DatabaseFactory.openShared(file, SharedDatabase.CHAT_V2, migrations).use { database ->
            val loaded = checkNotNull(SqlChatRepository(database).load(SESSION_ID))
            assertEquals(ids, loaded.messages.single().blockIds)
            val ordered = loaded.blocks.sortedBy { it.blockIndex }
            assertEquals(ids, ordered.map { it.id })
            assertEquals(blocks.map { it.type to it.details.content }, ordered.map { it.type to it.details.content })
            assertTrue(loaded.blocks.all { it.details.toolInput == null && it.details.toolOutput == null })
        }
    }

    private data class Replay(
        val result: ProviderStreamResult,
        val events: List<ProviderStreamEvent>,
        val snapshot: AssistantTurnSnapshot,
        val blocks: List<ChatBlock>,
    )

    private data class ReplayTarget(
        val selection: ProviderSelection,
        val endpoint: String,
        val messages: List<ProviderMessage>,
        val tools: List<ProviderTool>,
        val token: String = "s310-synthetic-fixture-key",
        val sessionId: String? = null,
    )

    private companion object {
        const val MESSAGE_ID = "msg_s310_replay"
        const val SESSION_ID = "sess_s310_replay"
        const val TIMESTAMP = "2026-11-28T12:00:00Z"
    }
}
