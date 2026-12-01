package com.deepstudent.features.chat.data

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnBlockKind
import com.deepstudent.features.chat.backend.application.ChatGenerationPlanner
import com.deepstudent.features.chat.backend.application.ChatVariantOutcome
import com.deepstudent.features.chat.backend.application.ChatVariantPhase
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class SqlChatGenerationStoreTest {
    private val root = Files.createTempDirectory("s315-turn").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val now = Instant.parse("2026-11-30T04:00:00Z")
    private val sessionId = "sess_history"
    private val task = TaskId.parse("task_s315_store")
    private val model = ChatGenerationModel("m", "cfg", JsonValue.Object.EMPTY)

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun editRewindsOnceAndRecoversPartialWithoutACompletionFact() = runBlocking {
        val plan = open().use { db ->
            seed(db)
            val store = SqlChatGenerationStore({ db })
            val source = store.source(sessionId)
            val edit =
                ChatGenerationRequest("edit", sessionId, source.revision, ChatGenerationIntent.Edit("msg_user", "new"), listOf(model))
            val plan = ChatGenerationPlanner.plan(source, edit, task, 1, now)
            store.begin(plan)
            store.start(plan, plan.slots.single(), now)
            store.append(plan, plan.slots.single(), listOf(block("blk_live", "partial")), now)
            plan
        }
        open().use { db ->
            val store = SqlChatGenerationStore({ db })
            store.interrupt(task, 1, now.plusSeconds(1))
            val result = SqlChatRepository(db).load(sessionId)!!
            assertEquals(listOf("msg_user", plan.assistantId), result.messages.map { it.id })
            assertEquals("new", result.blocks.first().details.content)
            assertNull(result.blocks.first().storage.llmContent)
            assertEquals("partial", result.blocks.last().details.content)
            assertEquals("error", result.blocks.last().status)
            assertNull(
                db.query("SELECT state FROM __android_chat_turn_facts WHERE task_id=?", listOf(text(task.value))) {
                    it.text(0)
                }.singleOrNull(),
            )
        }
    }

    @Test fun parallelRowsAndActivePointerSettleIndependentlyAcrossReopen() = runBlocking {
        val assistant = open().use { db ->
            val store = SqlChatGenerationStore({ db })
            val send = ChatGenerationRequest("send", sessionId, null, ChatGenerationIntent.Send("ask"), listOf(model, model))
            val plan = ChatGenerationPlanner.plan(store.source(sessionId), send, task, 1, now)
            store.begin(plan)
            val (first, second) = plan.slots
            store.start(plan, first, now)
            store.start(plan, second, now)
            store.append(plan, first, listOf(block("blk_first", "partial")), now)
            store.settle(plan, first, ChatVariantOutcome(ChatVariantPhase.CANCELLED), now)
            store.append(plan, second, listOf(block("blk_second", "done")), now)
            store.settle(plan, second, ChatVariantOutcome(ChatVariantPhase.SUCCESS), now)
            store.complete(plan, now)
            plan.assistantId to second.id
        }
        open().use { db ->
            val chat = SqlChatRepository(db).load(sessionId)!!
            val message = chat.messages.single { it.id == assistant.first }
            assertEquals(listOf("cancelled", "success"), message.variantItems()!!.map { it.status })
            assertEquals(assistant.second, message.links.activeVariantId)
            assertEquals(setOf("partial", "done"), chat.blocks.filter { it.messageId == message.id }.map { it.details.content }.toSet())
        }
    }

    @Test fun explicitEmptyEditClearsAttachmentRowsInTheRewindTransaction() = runBlocking {
        open().use { db ->
            seed(db)
            db.execute("UPDATE chat_v2_messages SET attachments_json='[{\"id\":\"att_old\"}]' WHERE id='msg_user'")
            db.execute(
                """INSERT INTO chat_v2_attachments(id,message_id,name,type,mime_type,size,created_at)
                VALUES('att_old','msg_user','note','document','text/plain',1,'t')""",
            )
            val store = SqlChatGenerationStore({ db })
            val source = store.source(sessionId)
            val edit = ChatGenerationRequest(
                "clear",
                sessionId,
                source.revision,
                ChatGenerationIntent.Edit("msg_user", "new"),
                listOf(model),
                com.deepstudent.features.chat.api.ChatAttachmentOptions(emptyList(), images = false, audio = false),
            )
            val plan = ChatGenerationPlanner.plan(source, edit, task, 1, now)
            store.begin(plan)
            val user = SqlChatRepository(db).load(sessionId)!!.messages.first()
            assertNull(user.payload.attachments)
            assertEquals(0L, db.query("SELECT count(*) FROM chat_v2_attachments") { it.long(0) }.single())
        }
    }

    @Test fun retryClearsOnlyTheTargetVariantsPreviousReplyState() = runBlocking {
        open().use { db ->
            seed(db)
            db.execute(
                """UPDATE chat_v2_messages SET active_variant_id='var_keep',variants_json='[
                  {"id":"var_retry","status":"error","blockIds":["blk_answer"],"meta":{
                    "providerState":{"items":[]},"stateScope":"previous","responseReasoningItems":{},
                    "openai_responses_web_search_items":[],"toolResults":[],"canonicalArtifacts":[],"future":true}},
                  {"id":"var_keep","status":"success","blockIds":[],"meta":{"stateScope":"sibling"}}
                ]' WHERE id='msg_assistant'
                """.trimIndent(),
            )
            val store = SqlChatGenerationStore({ db })
            val source = store.source(sessionId)
            val retry = ChatGenerationRequest(
                "retry-slot",
                sessionId,
                source.revision,
                ChatGenerationIntent.RetryVariants("msg_assistant"),
                listOf(ChatGenerationModel("m", "cfg", JsonValue.Object.EMPTY, retryVariantId = "var_retry")),
            )
            val plan = ChatGenerationPlanner.plan(source, retry, task, 1, now)
            val slot = plan.slots.single()
            store.begin(plan)
            store.start(plan, slot, now)
            store.settle(plan, slot, ChatVariantOutcome(ChatVariantPhase.SUCCESS), now)
            store.complete(plan, now)
            val result = store.readback(task, 1)!!.assistant
            assertEquals("var_retry", result.links.activeVariantId)
            val (retried, sibling) = result.variantItems()!!
            assertEquals(JsonValue.parseObject("""{"future":true}"""), retried.metadata)
            assertEquals(JsonValue.parseObject("""{"stateScope":"sibling"}"""), sibling.metadata)
        }
    }

    @Test fun changedSourceRejectsRewindWithoutRemovingAnything() = runBlocking {
        open().use { db ->
            seed(db)
            val store = SqlChatGenerationStore({ db })
            val source = store.source(sessionId)
            val retry =
                ChatGenerationRequest(
                    "retry",
                    sessionId,
                    source.revision,
                    ChatGenerationIntent.RetryMessage("msg_assistant"),
                    listOf(model),
                )
            val plan = ChatGenerationPlanner.plan(source, retry, task, 1, now)
            db.execute("UPDATE chat_v2_blocks SET content='newer' WHERE id='blk_user'")
            val denied = runCatching { store.begin(plan) }.exceptionOrNull() as DstuException
            assertEquals("CHAT_HISTORY_CONFLICT", denied.error.code)
            val current = SqlChatRepository(db).load(sessionId)!!
            assertEquals(listOf("msg_user", "msg_assistant", "msg_tail"), current.messages.map { it.id })
            assertTrue(current.blocks.any { it.details.content == "newer" })
        }
    }

    private fun open() = DatabaseFactory.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations)
    private fun block(id: String, content: String) = ChatTurnBlock(id, ChatTurnBlockKind.CONTENT, content)
    private suspend fun seed(db: SqlDatabase) {
        val chat = ChatConversation(
            ChatSession(sessionId, "chat", now.toString(), now.toString()),
            listOf(
                ChatMessage("msg_user", sessionId, "user", listOf("blk_user"), 1),
                ChatMessage("msg_assistant", sessionId, "assistant", listOf("blk_answer"), 2),
                ChatMessage("msg_tail", sessionId, "user", emptyList(), 3),
            ),
            listOf(
                ChatBlock("blk_user", "msg_user", "content", "success", 0, BlockDetails(content = "old")),
                ChatBlock("blk_answer", "msg_assistant", "content", "success", 0, BlockDetails(content = "old reply")),
            ),
        )
        SqlChatRepository(db).save(chat)
        db.execute("UPDATE chat_v2_blocks SET llm_content='stale replay' WHERE id='blk_user'")
    }
}
