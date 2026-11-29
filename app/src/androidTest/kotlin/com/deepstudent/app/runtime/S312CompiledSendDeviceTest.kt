package com.deepstudent.app.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.backend.context.ContextBudget
import com.deepstudent.features.chat.backend.context.InjectedContext
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.VendorConfig
import com.deepstudent.services.providers.api.VendorConnection
import com.deepstudent.services.providers.api.VendorIdentity
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class S312CompiledSendDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = DstuApplication.from(instrumentation.targetContext)

    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", instrumentation.targetContext.packageName)
    }

    @Test fun outgoingRequestUsesActiveSummaryAndRuntimeFactsWithoutRewritingOriginalHistory(): Unit = runBlocking {
        val sessionId = "sess_${UUID.randomUUID()}"
        val earlier = listOf("old original question", "summary & <only>", "preserved tail")
        val storage = app.storage()
        val now = Instant.now().minusSeconds(30)
        val messages = earlier.indices.map { index ->
            ChatMessage(
                "msg_${sessionId}_$index",
                sessionId,
                if (index ==
                    1
                ) {
                    "assistant"
                } else {
                    "user"
                },
                listOf("blk_${sessionId}_$index"),
                now.toEpochMilli() + index,
            )
        }
        val blocks = messages.mapIndexed { index, message ->
            ChatBlock(
                message.blockIds.single(),
                message.id,
                if (index ==
                    1
                ) {
                    "compaction_summary"
                } else {
                    "content"
                },
                "success",
                0,
                BlockDetails(earlier[index]),
            )
        }
        storage.chatRepository.save(
            ChatConversation(ChatSession(sessionId, "general_chat", now.toString(), now.toString()), messages, blocks),
        )
        val db = storage.chatDatabase()
        val compactionId = "compact_$sessionId"
        db.transaction {
            execute(
                """INSERT INTO chat_v2_compactions(id,session_id,summary_message_id,tail_start_message_id,tail_start_time_created,created_at)
                   VALUES(?,?,?,?,?,?)""",
                listOf(compactionId, sessionId, messages[1].id, messages[2].id).map(SqlValue::Text) +
                    List(2) { SqlValue.Integer(now.toEpochMilli() + 2) },
            )
            execute("UPDATE chat_v2_sessions SET last_compaction_id=? WHERE id=?", listOf(compactionId, sessionId).map(SqlValue::Text))
        }
        MockWebServer().use { peer ->
            peer.start(InetAddress.getByName("127.0.0.1"), 0)
            peer.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(REPLY))
            val current = "today & <question>"
            val input = MainTurnContext(
                references = listOf(InjectedContext.FormattedBlock.Text("<resource>synthetic passage</resource>")),
                memorySources = listOf("notes & <sample>"),
            )
            val result = app.runtime().providers.conversations.call(turn(peer, sessionId, current, input))
            assertTrue("$result", result is ProviderResult.Success)
            val request = checkNotNull(peer.takeRequest(5, TimeUnit.SECONDS))
            val wire = checkNotNull(JsonValue.parseObject(request.body.readUtf8())["messages"] as? JsonValue.Array)
            val contents = wire.values.mapNotNull { ((it as? JsonValue.Object)?.get("content") as? JsonValue.Text)?.value }
            val summaryIndex = contents.indexOfFirst { it.startsWith("<compacted_context>") && "summary ＆ ＜only＞" in it }
            assertTrue("active summary missing from actual provider request", summaryIndex >= 0)
            val tailIndex = contents.indexOf("preserved tail")
            assertTrue(tailIndex > summaryIndex)
            assertFalse(contents.any { "old original question" in it })
            val user = contents.last()
            assertTrue(user.startsWith("<user_query>\ntoday &amp; &lt;question&gt;\n</user_query>"))
            assertTrue("<runtime_facts>" in user && "platform: android" in user)
            val resource = user.indexOf("<resource>synthetic passage</resource>")
            assertTrue(resource > user.indexOf("</runtime_facts>"))
            assertTrue(user.indexOf("<memory>\n[记忆-1] notes &amp; &lt;sample&gt;") > resource)
            val saved = checkNotNull(storage.chatRepository.load(sessionId))
            for (block in blocks) assertEquals(block.details.content, saved.blocks.single { it.id == block.id }.details.content)
            assertTrue(saved.blocks.any { it.details.content == current })
        }
    }

    @Test fun contextOverBudgetCannotSendOrCreateAConversation(): Unit = runBlocking {
        val session = "sess_${UUID.randomUUID()}"
        MockWebServer().use { peer ->
            peer.start(InetAddress.getByName("127.0.0.1"), 0)
            peer.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(REPLY))
            val context = MainTurnContext(budget = ContextBudget(tokenBudget = 1))
            val result = app.runtime().providers.conversations.call(turn(peer, session, "synthetic prompt", context))
            assertEquals(ProviderFailureCode.CONTEXT_WINDOW_EXCEEDED, (result as? ProviderResult.Failure)?.failure?.code)
            assertEquals(0, peer.requestCount)
            assertEquals(null, app.storage().chatRepository.load(session))
        }
    }

    private fun turn(peer: MockWebServer, session: String, query: String, context: MainTurnContext): MainProviderTurn {
        val vendor = VendorConfig(VendorIdentity("s312-local", "custom"), VendorConnection(peer.url("/v1").toString(), AuthMode.NONE))
        val selection = ProviderSelection(
            vendor,
            ModelProfile("s312-local-model", vendor.id, "fixture-model"),
            explicitProtocol = ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
        )
        return MainProviderTurn(
            selection,
            session,
            ProviderMessage(ProviderRole.USER, query),
            context = context,
            confirmation = fixtureModel(selection),
        )
    }

    private companion object {
        const val REPLY = "data: {\"choices\":[{\"delta\":{\"content\":\"answer\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
    }
}
