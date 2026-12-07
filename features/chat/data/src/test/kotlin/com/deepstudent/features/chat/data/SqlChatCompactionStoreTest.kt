package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.BlockTiming
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatCompactionCommit
import com.deepstudent.features.chat.api.ChatCompactionRange
import com.deepstudent.features.chat.api.ChatCompactionSummary
import com.deepstudent.features.chat.api.ChatContextHistoryReader
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MemoryFlushSegment
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SqlChatCompactionStoreTest {
    private val root = Files.createTempDirectory("s324-chat-compaction").toFile()
    private val dbFile = root.resolve("chat_v2.db")
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val session = "sess_s324_compaction"
    private val messageIds = listOf("user0", "assistant0", "user1", "assistant1", "user2", "assistant2")

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun commitAtomicallyPersistsSummaryLineageActivePointerAndFlushRowsAcrossReopen() = runBlocking {
        val compactionId: String
        open().use { db ->
            seed(db)
            val store = SqlChatCompactionStore { db }
            assertTrue(store.commit(request()))
            compactionId = db.query("SELECT id FROM chat_v2_compactions WHERE session_id=?", listOf(text(session))) { it.text(0) }.single()
            assertEquals(
                listOf(compactionId),
                db.query("SELECT last_compaction_id FROM chat_v2_sessions WHERE id=?", listOf(text(session))) {
                    it.text(0)
                },
            )
            assertEquals(1L, db.query("SELECT COUNT(*) FROM chat_v2_blocks WHERE block_type='compaction_summary'") { it.long(0) }.single())
            assertEquals(
                listOf("first frozen segment", "second frozen segment"),
                db.query(
                    "SELECT segment_text FROM chat_v2_compaction_memory_flushes ORDER BY segment_ordinal",
                ) { it.text(0) },
            )
            assertEquals(
                0L,
                db.query(
                    "SELECT COUNT(*) FROM chat_v2_messages WHERE id IN ('user0','assistant0','user1','assistant1') AND deleted_at IS NOT NULL",
                ) {
                    it.long(0)
                }.single(),
            )
        }
        open().use { db ->
            val captured = SqlChatContextHistoryReader { db }.capture(session)!!
            assertEquals(compactionId, captured.compaction?.id)
            assertEquals("user2", captured.compaction?.tailStartMessageId)
            assertEquals(messageIds, captured.turn.conversation.messages.filter { it.id in messageIds }.map { it.id })
            assertEquals(7, captured.turn.conversation.messages.size)
            assertNull(
                db.query("SELECT previous_compaction_id FROM chat_v2_compactions WHERE id=?", listOf(text(compactionId))) {
                    if (it.isNull(0)) null else it.text(0)
                }.single(),
            )
        }
    }

    @Test fun staleMessageSnapshotDoesNotCommit() = runBlocking {
        open().use { db ->
            seed(db)
            db.execute(
                "INSERT INTO chat_v2_messages(id,session_id,role,block_ids_json,timestamp) VALUES(?,?, 'assistant','[]',?)",
                listOf(text("assistant_concurrent"), text(session), integer(7L)),
            )
            val store = SqlChatCompactionStore { db }
            assertFalse(store.commit(request()))
            assertEquals(0L, db.query("SELECT COUNT(*) FROM chat_v2_compactions") { it.long(0) }.single())
        }
    }

    @Test fun failureAtFlushEnqueueRollsBackSummaryBlockRecordAndActivePointer() = runBlocking {
        open().use { db ->
            seed(db)
            val broken = FailingDatabase(db, "INSERT OR IGNORE INTO chat_v2_compaction_memory_flushes")
            assertThrows(IllegalStateException::class.java) {
                runBlocking { SqlChatCompactionStore { broken }.commit(request()) }
            }
            assertEquals(0L, db.query("SELECT COUNT(*) FROM chat_v2_compactions") { it.long(0) }.single())
            assertEquals(0L, db.query("SELECT COUNT(*) FROM chat_v2_messages WHERE id LIKE 'msg_%'") { it.long(0) }.single())
            assertNull(
                db.query("SELECT last_compaction_id FROM chat_v2_sessions WHERE id=?", listOf(text(session))) {
                    if (it.isNull(0)) null else it.text(0)
                }.single(),
            )
            assertEquals(
                0L,
                db.query("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='chat_v2_compaction_memory_flushes'") {
                    it.long(0)
                }.single(),
            )
        }
    }

    @Test fun flushLeaseCannotOvertakeEarlierSegmentAndCompletionClearsPayload() = runBlocking {
        open().use { db ->
            seed(db)
            val store = SqlChatCompactionStore { db }
            store.commit(request())
            val first = store.claimNext(session, "worker_a", 100L)!!
            assertEquals(0, first.ordinal)
            assertNull(store.claimNext(session, "worker_b", 101L))
            assertTrue(store.saveExtraction(first.segmentId, "worker_a", "{\"facts\":[]}", 102L))
            assertTrue(store.complete(first.segmentId, "worker_a", 103L))
            val second = store.claimNext(session, "worker_b", 104L)!!
            assertEquals(1, second.ordinal)
            assertTrue(store.release(second.segmentId, "worker_b", "MEMORY_FLUSH_FAILED", 105L))
            val retried = store.claimNext(session, "worker_c", 105L + 15 * 60 * 1000L)!!
            assertEquals(second.segmentId, retried.segmentId)
            val firstStored = db.query(
                "SELECT segment_text,extraction_json,status FROM chat_v2_compaction_memory_flushes WHERE segment_id=?",
                listOf(text(first.segmentId)),
            ) { Triple(it.text(0), if (it.isNull(1)) null else it.text(1), it.text(2)) }.single()
            assertEquals("", firstStored.first)
            assertNull(firstStored.second)
            assertEquals("completed", firstStored.third)
        }
    }

    @Test fun expiredFlushLeaseRestartsWithSavedExtractionAndProgressBeforeNextSegment() = runBlocking {
        val firstSegment = "seg_s324_0"
        open().use { db ->
            seed(db)
            val store = SqlChatCompactionStore { db }
            store.commit(request())
            val claimed = store.claimNext(session, "worker_before_restart", 1_000L)!!
            assertEquals(firstSegment, claimed.segmentId)
            assertTrue(store.saveExtraction(claimed.segmentId, "worker_before_restart", "{\"facts\":[{\"title\":\"x\"}]}", 1_001L))
            assertTrue(store.updateProgress(claimed.segmentId, "worker_before_restart", facts = 1, activities = 0, nowMillis = 1_002L))
        }
        open().use { db ->
            val store = SqlChatCompactionStore { db }
            assertNull(store.claimNext(session, "too_early", 900_999L))
            val recovered = store.claimNext(session, "worker_after_restart", 901_002L)!!
            assertEquals(firstSegment, recovered.segmentId)
            assertEquals("{\"facts\":[{\"title\":\"x\"}]}", recovered.extractionJson)
            assertEquals(1, recovered.factsCompleted)
            assertTrue(store.complete(recovered.segmentId, "worker_after_restart", 901_003L))
            val next = store.claimNext(session, "worker_after_restart", 901_004L)!!
            assertEquals(1, next.ordinal)
            assertEquals("second frozen segment", next.text)
        }
    }

    private fun request() = ChatCompactionCommit(
        sessionId = session,
        range = ChatCompactionRange(null, messageIds, "user0", "user2"),
        summary = ChatCompactionSummary("Historical summary", "auto", true, false, "locked-model", "locked-profile"),
        createdAtMillis = 50,
        memoryFlushSegments = listOf(
            MemoryFlushSegment("seg_s324_0", 0, "first frozen segment"),
            MemoryFlushSegment("seg_s324_1", 1, "second frozen segment"),
        ),
    )

    private fun seed(db: SqlDatabase) {
        db.transaction {
            putSession(ChatSession(session, "general_chat", "2026-12-06T00:00:00Z", "2026-12-06T00:00:00Z"))
            messageIds.forEachIndexed { index, id ->
                val user = index % 2 == 0
                val blockId = "blk_$id"
                putMessage(ChatMessage(id, session, if (user) "user" else "assistant", listOf(blockId), index.toLong() + 1))
                putBlock(
                    ChatBlock(blockId, id, "content", "success", 0, BlockDetails(content = "content $id"), BlockTiming()),
                    session,
                )
            }
        }
    }

    private fun open() = DatabaseFactory.openShared(dbFile, SharedDatabase.CHAT_V2, migrations)

    private class FailingDatabase(private val delegate: SqlDatabase, private val needle: String) : SqlDatabase by delegate {
        override fun <T> transaction(block: SqlOperations.() -> T): T = delegate.transaction {
            val transaction = this
            block(object : SqlOperations {
                override fun <R> query(sql: String, args: List<SqlValue>, map: (SqlRow) -> R): List<R> = transaction.query(sql, args, map)

                override fun execute(sql: String, args: List<SqlValue>) {
                    if (sql.contains(needle)) error("injected transaction failure")
                    transaction.execute(sql, args)
                }
            })
        }

        override fun <T> readSnapshot(block: SqlReadOperations.() -> T): T = delegate.readSnapshot(block)
    }
}
