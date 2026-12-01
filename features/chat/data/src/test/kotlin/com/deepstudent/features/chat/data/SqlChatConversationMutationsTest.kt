package com.deepstudent.features.chat.data

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MessageLinks
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.features.chat.api.SessionDetails
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class SqlChatConversationMutationsTest {
    private val root = Files.createTempDirectory("s315-conversation").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val now = Instant.parse("2026-11-30T04:00:00Z")
    private val source = "sess_source"

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun branchesThroughCutWithRemappedIdsAndUntouchedSource() = runBlocking {
        val branch = open().use { db ->
            seed(db)
            val commands = commands(db)
            commands.branch(commands.target("msg_a"))
        }
        open().use { db ->
            val original = SqlChatRepository(db).load(source)!!
            val copied = SqlChatRepository(db).load(branch.sessionId)!!
            assertEquals(listOf("msg_u", "msg_a", "msg_tail"), original.messages.map { it.id })
            assertEquals("var_good", original.messages[1].links.activeVariantId)
            assertEquals(listOf(branch.ids.messages["msg_u"], branch.ids.messages["msg_a"]), copied.messages.map { it.id })
            assertFalse(branch.ids.messages.containsKey("msg_tail"))
            assertEquals("Source (branch)", copied.session.details.title)
            assertEquals("chat", copied.session.mode)
            assertEquals(true, copied.session.details.titleLocked)
            assertEquals("stable-u", copied.messages.first().links.persistentStableId)
            val assistant = copied.messages.last()
            assertEquals(copied.messages.first().id, assistant.links.parentId)
            assertNull(assistant.links.supersedes)
            assertEquals(branch.ids.variants["var_good"], assistant.links.activeVariantId)
            assertEquals(JsonValue.Null, assistant.variantItems()!!.first().value["future"])
            val block = copied.blocks.single { it.id == branch.ids.blocks["blk_good"] }
            assertEquals(branch.ids.variants["var_good"], block.details.variantId)
            assertEquals(JsonValue.text(assistant.id), (block.details.toolInput as JsonValue.Object)["message"])
            assertEquals("replay", block.storage.llmContent)
            assertEquals("tool-original", block.storage.toolCallId)
            val shared = assistant.payload.sharedContext as JsonValue.Object
            assertEquals(JsonValue.text(branch.ids.blocks.getValue("blk_u")), shared["ragBlockId"])
            assertFalse(shared.containsKey("memoryBlockId"))
            assertEquals("asset/path", db.scalar("SELECT storage_path FROM chat_v2_attachments WHERE message_id=?", assistant.id))
            assertNotEquals("att_original", db.scalar("SELECT id FROM chat_v2_attachments WHERE message_id=?", assistant.id))
            assertNull(db.scalar("SELECT input_value FROM chat_v2_session_state WHERE session_id=?", branch.sessionId))
            assertEquals(
                "{\"theme\":true}",
                db.scalar("SELECT features_json FROM chat_v2_session_state WHERE session_id=?", branch.sessionId),
            )
        }
    }

    @Test fun branchCopiesAnActiveSummaryOutsideTheCutAndRemapsItsBoundary() = runBlocking {
        val branch = open().use { db ->
            seed(db)
            db.execute("UPDATE chat_v2_sessions SET last_compaction_id='cmp_source' WHERE id='sess_source'")
            db.execute(
                """INSERT INTO chat_v2_messages(id,session_id,role,block_ids_json,timestamp,parent_id)
                VALUES('msg_summary','sess_source','assistant','["blk_summary"]',4,'msg_tail')""",
            )
            db.execute(
                """INSERT INTO chat_v2_blocks(id,message_id,block_type,status,content,tool_output_json)
                VALUES('blk_summary','msg_summary','compaction_summary','success','earlier facts','{"compactionId":"cmp_source","tokensBefore":9}')""",
            )
            db.execute(
                """INSERT INTO chat_v2_compactions(id,session_id,summary_message_id,tail_start_message_id,tail_start_time_created,
                range_start_message_id,range_end_message_id,created_at,compacted_message_count)
                VALUES('cmp_source','sess_source','msg_summary','msg_summary',1,'msg_u','msg_u',4,1)""",
            )
            val commands = commands(db)
            commands.branch(commands.target("msg_u"))
        }
        open().use { db ->
            val reader = SqlChatContextHistoryReader { db }
            val copied = checkNotNull(reader.capture(branch.sessionId))
            val summary = checkNotNull(copied.compaction)
            val copiedId = branch.ids.messages.getValue("msg_summary")
            assertNotEquals("cmp_source", summary.id)
            assertEquals(copiedId, summary.summaryMessageId)
            assertEquals(copiedId, summary.tailStartMessageId)
            assertEquals(branch.ids.messages.getValue("msg_u"), summary.rangeEndMessageId)
            val chat = copied.turn.conversation
            assertEquals(listOf(branch.ids.messages.getValue("msg_u"), copiedId), chat.messages.map { it.id })
            assertNull(chat.messages.last().links.parentId)
            val block = chat.blocks.single { it.messageId == copiedId }
            assertEquals("earlier facts", block.details.content)
            val meta = block.details.toolOutput as JsonValue.Object
            assertEquals(JsonValue.text(summary.id), meta["compactionId"])
            assertFalse(meta.containsKey("tokensBefore"))
            assertEquals("cmp_source", reader.capture(source)?.compaction?.id)
        }
    }

    @Test fun selectionAndDeletionRequireFreshRevisionAndPreserveSiblingBlocks() = runBlocking {
        open().use { db ->
            seed(db)
            val commands = commands(db)
            val old = commands.target("msg_a")
            expectCode("CHAT_VARIANT_NOT_ACTIVATABLE") { commands.selectVariant(old, "var_error") }
            commands.selectVariant(old, "var_cancelled")
            expectCode("CHAT_HISTORY_CONFLICT") { commands.deleteVariant(old, "var_good") }
            val result = commands.deleteVariant(commands.target("msg_a"), "var_cancelled")
            assertEquals("var_good", result.activeVariantId)
            val rows = SqlChatRepository(db).load(source)!!
            assertEquals(listOf("var_good", "var_error"), rows.messages[1].variantItems()!!.map { it.id })
            assertEquals(listOf("blk_good", "blk_error"), rows.messages[1].blockIds)
            assertTrue(rows.blocks.any { it.id == "blk_good" && it.details.content == "keep me" })
            assertFalse(rows.blocks.any { it.id == "blk_cancelled" })
            commands.deleteVariant(commands.target("msg_a"), "var_error")
            expectCode("CHAT_LAST_VARIANT") { commands.deleteVariant(commands.target("msg_a"), "var_good") }
        }
    }

    @Test fun copyAndDeleteRollBackWhenSqliteRejectsALaterWrite() = runBlocking {
        open().use { db ->
            seed(db)
            val commands = commands(db)
            val cut = commands.target("msg_a")
            db.execute(
                """CREATE TRIGGER fail_branch BEFORE INSERT ON chat_v2_blocks WHEN NEW.id<>'blk_good'
                BEGIN SELECT RAISE(ABORT, 'fixture rejects branch'); END""",
            )
            assertTrue(runCatching { commands.branch(cut) }.isFailure)
            assertEquals(listOf(source), db.query("SELECT id FROM chat_v2_sessions") { it.text(0) })
            db.execute(
                """CREATE TRIGGER fail_delete BEFORE UPDATE OF variants_json ON chat_v2_messages
                BEGIN SELECT RAISE(ABORT, 'fixture rejects delete'); END""",
            )
            assertTrue(runCatching { commands.deleteVariant(cut, "var_cancelled") }.isFailure)
            assertEquals("cancelled text", db.scalar("SELECT content FROM chat_v2_blocks WHERE id=?", "blk_cancelled"))
            assertEquals(cut.revision, commands.target("msg_a").revision)
        }
    }

    @Test fun blockOnlyMutationInvalidatesAViewedCut() = runBlocking {
        open().use { db ->
            seed(db)
            val commands = commands(db)
            val old = commands.target("msg_a")
            db.execute("UPDATE chat_v2_blocks SET content='other tab' WHERE id='blk_u'")
            expectCode("CHAT_HISTORY_CONFLICT") { commands.branch(old) }
            assertEquals(listOf(source), db.query("SELECT id FROM chat_v2_sessions") { it.text(0) })
        }
    }

    private fun open() = DatabaseFactory.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations)
    private fun commands(db: SqlDatabase) = SqlChatConversationMutations({ db }, clock = { now })
    private suspend fun SqlChatConversationMutations.target(messageId: String) =
        ChatMessageTarget(source, messageId, checkNotNull(snapshot(source)).revision)

    private suspend fun expectCode(code: String, action: suspend () -> Unit) {
        val result = runCatching { action() }.exceptionOrNull() as? DstuException
        assertEquals(code, result?.error?.code)
    }

    private suspend fun seed(db: SqlDatabase) {
        val session = ChatSession(source, "general_chat", now.toString(), now.toString(), details = SessionDetails(title = "Source"))
        val user = ChatMessage("msg_u", source, "user", listOf("blk_u"), 1, MessageLinks(persistentStableId = "stable-u"))
        val assistant = ChatMessage(
            "msg_a",
            source,
            "assistant",
            listOf("blk_good", "blk_error", "blk_cancelled"),
            2,
            MessageLinks(parentId = "msg_u", supersedes = "msg_tail", activeVariantId = "var_good"),
            MessagePayload(
                attachments = JsonValue.parse("""[{"id":"att_original","storagePath":"asset/path"}]"""),
                variants = JsonValue.parse(
                    """[{"id":"var_good","modelId":"a","status":"success","createdAt":1,"blockIds":["blk_good"],"future":null},
                    {"id":"var_error","modelId":"b","status":"error","createdAt":2,"blockIds":["blk_error"]},
                    {"id":"var_cancelled","modelId":"c","status":"cancelled","createdAt":3,"blockIds":["blk_cancelled"]}]""",
                ),
                sharedContext = JsonValue.parse("""{"ragBlockId":"blk_u","memoryBlockId":"blk_missing","ragSources":[{"title":"r"}]}"""),
            ),
        )
        val tail = ChatMessage("msg_tail", source, "user", emptyList(), 3)
        SqlChatRepository(db).save(ChatConversation(session, listOf(user, assistant, tail), blocks()))
        db.execute("UPDATE chat_v2_blocks SET llm_content='replay',tool_call_id='tool-original',round_text='round' WHERE id='blk_good'")
        db.execute(
            """INSERT INTO chat_v2_attachments(id,message_id,name,type,mime_type,size,status,storage_path,created_at,block_id)
            VALUES('att_original','msg_a','image','image','image/png',5,'ready','asset/path','t','blk_good')""",
        )
        db.execute(
            """INSERT INTO chat_v2_session_state(session_id,input_value,features_json,updated_at)
            VALUES('sess_source','private draft','{"theme":true}','t')""",
        )
    }

    private fun blocks() = listOf(
        ChatBlock("blk_u", "msg_u", "content", "success", 0, BlockDetails(content = "question")),
        ChatBlock(
            "blk_good",
            "msg_a",
            "content",
            "success",
            0,
            BlockDetails(
                content = "keep me",
                toolInput = JsonValue.parse("""{"message":"msg_a"}"""),
                variantId = "var_good",
            ),
        ),
        ChatBlock("blk_error", "msg_a", "content", "error", 1, BlockDetails(content = "old error", variantId = "var_error")),
        ChatBlock("blk_cancelled", "msg_a", "content", "error", 2, BlockDetails(content = "cancelled text", variantId = "var_cancelled")),
    )

    private fun SqlDatabase.scalar(sql: String, arg: String) = query(sql, listOf(text(arg))) {
        if (it.isNull(0)) null else it.text(0)
    }.singleOrNull()
}
