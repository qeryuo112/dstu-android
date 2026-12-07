package com.deepstudent.app.runtime

import com.deepstudent.app.runtime.goal.S323GoalNetwork
import com.deepstudent.app.runtime.goal.s323Model
import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatCompactionCommit
import com.deepstudent.features.chat.api.ChatCompactionRange
import com.deepstudent.features.chat.api.ChatCompactionSummary
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MemoryFlushSegment
import com.deepstudent.features.chat.data.SqlChatCompactionStore
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.features.notes.api.MemoryNote
import com.deepstudent.features.notes.api.NoteDocument
import com.deepstudent.features.notes.api.WriteMemory
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderRawConfig
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.backend.ProviderRawConfigDecoder
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId

class S324MemoryFlushRecoveryTest {
    private val root = Files.createTempDirectory("s324-flush-recovery").toFile()
    private val migrations = s324Migrations()

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun activitiesFromOrderedSegmentsShareOneLocalDailyLog(): Unit = runBlocking {
        withS324Vfs(root, localClock("2026-12-06T21:34")) { vfs, notes ->
            openChat().use { chat ->
                val ledger = seedLedger(chat, segmentCount = 2)
                val firstResponse = s323Text("""{"facts":[],"activities":["$ACTIVITY_A","$ACTIVITY_B"]}""")
                val secondResponse = s323Text("""{"facts":[],"activities":["$ACTIVITY_A"]}""")
                ProviderReplayPeer(firstResponse).use { first ->
                    ProviderReplayPeer(secondResponse).use { second ->
                        S323GoalNetwork(listOf(first, second)) {}.use { network ->
                            val worker = MainMemoryFlushWorker(ledger, notes, ProviderConfigResolver(), access(network), NoopLogger)
                            assertEquals(2, worker.drain(SESSION, selection()))
                            assertEquals(2, network.requests)
                        }
                    }
                }
                val logs = notes.list(includeDeleted = false).filter { it.title.startsWith("__daily_log_") }
                assertEquals("active daily log titles", listOf("__daily_log_2026-12-06__"), logs.map { it.title })
                val log = logs.single()
                assertEquals(listOf("学习日志"), vfs.logFolderTitles(log.id))
                assertEquals(listOf("daily_log", "_daily_log_date:2026-12-06", "_type:study", "_purpose:systemic"), log.tags)
                assertEquals("- [21:34] $ACTIVITY_A\n- [21:34] $ACTIVITY_B", log.content)
                assertEquals(1L, vfs.noteCount())
                assertEquals(
                    listOf(FlushRow("completed", "", null, 0, 1, 2), FlushRow("completed", "", null, 0, 1, 1)),
                    chat.flushRows(),
                )
                val receipts = vfs.writeReceipts()
                assertEquals(setOf(log.id), receipts.values.map(WriteReceipt::noteId).toSet())
                assertEquals(
                    mapOf(
                        activityKey(FIRST_SEGMENT, 0) to "ADD",
                        activityKey(FIRST_SEGMENT, 1) to "APPEND",
                        activityKey(SECOND_SEGMENT, 0) to "NOOP",
                    ),
                    receipts.mapValues { it.value.event },
                )
            }
        }
    }

    @Test fun reopensBothStoresAndResumesInOrderWithTheOriginalFactReceipt(): Unit = runBlocking {
        val originalNoteId = withS324Vfs(root) { _, notes ->
            openChat().use { chat ->
                val ledger = seedLedger(chat, segmentCount = 2)
                val first = checkNotNull(ledger.claimNext(SESSION, "before_restart", 1_000L))
                assertEquals(FIRST_SEGMENT, first.segmentId)
                assertNull(ledger.claimNext(SESSION, "competing_worker", 1_001L))
                assertTrue(ledger.saveExtraction(first.segmentId, "before_restart", extraction(FIRST_TITLE, FIRST_CONTENT), 1_002L))
                notes.writeMemory(WriteMemory(receiptKey(FIRST_SEGMENT), FIRST_TITLE, FIRST_CONTENT, listOf("_type:fact"))).id.also {
                    assertEquals(listOf(0L, 0L), chat.flushRows().map(FlushRow::facts))
                }
            }
        }
        withS324Vfs(root) { vfs, notes ->
            openChat().use { chat ->
                val ledger = SqlChatCompactionStore { chat }
                assertEquals(listOf("processing", "pending"), chat.flushRows().map(FlushRow::status))
                assertEquals(listOf(0L, 0L), chat.flushRows().map(FlushRow::facts))
                assertEquals(originalNoteId, notes.searchMemory(FIRST_CONTENT).single().id)
                ProviderReplayPeer(s323Text(extraction(SECOND_TITLE, SECOND_CONTENT))).use { peer ->
                    var firstCompletedBeforeSecondExtraction = false
                    S323GoalNetwork(listOf(peer)) {
                        firstCompletedBeforeSecondExtraction = chat.flushRows().first().status == "completed"
                    }.use { network ->
                        val worker = MainMemoryFlushWorker(ledger, notes, ProviderConfigResolver(), access(network), NoopLogger)
                        assertEquals(2, worker.drain(SESSION, selection()))
                        assertEquals(1, network.requests)
                        assertTrue(firstCompletedBeforeSecondExtraction)
                        assertTrue(peer.captured().body.contains("second segment transcript"))
                        val completed = chat.flushRows()
                        assertEquals(
                            listOf(FlushRow("completed", "", null, 1, 2), FlushRow("completed", "", null, 1, 1)),
                            completed,
                        )
                        val receipts = vfs.receipts()
                        val secondNote = notes.searchMemory(SECOND_CONTENT).single()
                        assertEquals(
                            mapOf(receiptKey(FIRST_SEGMENT) to originalNoteId, receiptKey(SECOND_SEGMENT) to secondNote.id),
                            receipts,
                        )
                        assertEquals(originalNoteId, notes.searchMemory(FIRST_CONTENT).single().id)
                        assertEquals(2L, vfs.noteCount())
                        assertEquals(0, worker.drain(SESSION, selection()))
                        assertEquals(1, network.requests)
                        assertEquals(completed, chat.flushRows())
                        assertEquals(receipts, vfs.receipts())
                        assertEquals(2L, vfs.noteCount())
                    }
                }
            }
        }
    }

    @Test fun reopensMixedFlushAcrossLocalDatesWithoutRewritingCommittedActivity(): Unit = runBlocking {
        val firstExtraction = mixedExtraction(FIRST_TITLE, FIRST_CONTENT, ACTIVITY_A)
        val before = commitFirstActivityWithoutProgress(firstExtraction)
        withS324Vfs(root, localClock("2026-12-07T08:13")) { vfs, notes ->
            openChat().use { chat ->
                val ledger = SqlChatCompactionStore { chat }
                assertEquals(listOf("processing", "pending"), chat.flushRows().map(FlushRow::status))
                assertEquals(FlushRow("processing", FIRST_TRANSCRIPT, firstExtraction, 1, 1), chat.flushRows().first())
                assertEquals(before.receipts, vfs.writeReceipts())
                assertEquals(before.log, notes.readMemory(before.log.id))
                val completed = listOf(FlushRow("completed", "", null, 1, 2, 1), FlushRow("completed", "", null, 1, 1, 1))
                val response = s323Text(mixedExtraction(SECOND_TITLE, SECOND_CONTENT, ACTIVITY_B))
                ProviderReplayPeer(response).use { peer ->
                    var firstWhileExtracting: FlushRow? = null
                    S323GoalNetwork(listOf(peer)) { firstWhileExtracting = chat.flushRows().first() }.use { network ->
                        val worker = MainMemoryFlushWorker(ledger, notes, ProviderConfigResolver(), access(network), NoopLogger)
                        assertEquals(2, worker.drain(SESSION, selection()))
                        assertEquals(1, network.requests)
                        assertEquals(completed.first(), firstWhileExtracting)
                        assertTrue(peer.captured().body.contains("second segment transcript"))
                        assertEquals(completed, chat.flushRows())
                        assertEquals(0L, chat.uncleanCompletedCount())
                        val after = notes.list(includeDeleted = false)
                        assertEquals(4, after.size)
                        assertEquals(before.fact, notes.searchMemory(FIRST_CONTENT).single())
                        val secondFact = notes.searchMemory(SECOND_CONTENT).single()
                        assertEquals(before.log, notes.readMemory(before.log.id))
                        val secondLog = after.single { it.title == "__daily_log_2026-12-07__" }
                        assertEquals("- [08:13] $ACTIVITY_B", secondLog.content)
                        val receipts = vfs.writeReceipts()
                        assertEquals(before.receipts, receipts.filterKeys { it in before.receipts })
                        assertEquals(
                            before.receipts.mapValues { it.value.noteId } +
                                mapOf(receiptKey(SECOND_SEGMENT) to secondFact.id, activityKey(SECOND_SEGMENT, 0) to secondLog.id),
                            receipts.mapValues { it.value.noteId },
                        )
                        assertEquals(0, worker.drain(SESSION, selection()))
                        assertEquals(1, network.requests)
                        assertEquals(completed, chat.flushRows())
                        assertEquals(after.map(NoteDocument::id), notes.list(includeDeleted = false).map(NoteDocument::id))
                        assertEquals(receipts, vfs.writeReceipts())
                    }
                }
            }
        }
    }

    private suspend fun commitFirstActivityWithoutProgress(extraction: String): BeforeRestart =
        withS324Vfs(root, localClock("2026-12-06T21:34")) { vfs, notes ->
            openChat().use { chat ->
                val ledger = seedLedger(chat, segmentCount = 2)
                // Backdate only the lease; the VFS clock models the original local write date.
                val first = checkNotNull(ledger.claimNext(SESSION, "before_restart", 1_000L))
                assertEquals(FIRST_SEGMENT, first.segmentId)
                assertTrue(ledger.saveExtraction(first.segmentId, "before_restart", extraction, 1_001L))
                val fact = notes.writeMemory(WriteMemory(receiptKey(FIRST_SEGMENT), FIRST_TITLE, FIRST_CONTENT, listOf("_type:fact")))
                assertTrue(ledger.updateProgress(first.segmentId, "before_restart", 1, 0, 1_002L))
                notes.appendMemoryActivity(activityKey(FIRST_SEGMENT, 0), ACTIVITY_A)
                val log = notes.list(includeDeleted = false).single { it.title == "__daily_log_2026-12-06__" }
                assertEquals("- [21:34] $ACTIVITY_A", log.content)
                val receipts = vfs.writeReceipts()
                assertEquals(
                    mapOf(receiptKey(FIRST_SEGMENT) to fact.id, activityKey(FIRST_SEGMENT, 0) to log.id),
                    receipts.mapValues { it.value.noteId },
                )
                BeforeRestart(fact, checkNotNull(notes.readMemory(log.id)), receipts)
            }
        }

    @Test fun malformedSavedExtractionLeavesTheLedgerForRetryWithoutWritingANote(): Unit = runBlocking {
        withS324Vfs(root) { vfs, notes ->
            openChat().use { chat ->
                val ledger = seedLedger(chat)
                val first = checkNotNull(ledger.claimNext(SESSION, "before_restart", 1_000L))
                val malformed = """{"facts":"invalid","activities":[]}"""
                assertTrue(ledger.saveExtraction(first.segmentId, "before_restart", malformed, 1_001L))
                S323GoalNetwork(emptyList()) {}.use { network ->
                    val worker = MainMemoryFlushWorker(ledger, notes, ProviderConfigResolver(), access(network), NoopLogger)
                    assertEquals(0, worker.drain(SESSION, selection()))
                    assertEquals(
                        FlushRow("processing", FIRST_TRANSCRIPT, malformed, 0, 2),
                        chat.flushRows().single(),
                    )
                    assertEquals(0, network.requests)
                    assertEquals(0L, vfs.noteCount())
                    assertTrue(vfs.receipts().isEmpty())
                    assertEquals(
                        "MEMORY_FLUSH_FAILED",
                        chat.query("SELECT last_error FROM chat_v2_compaction_memory_flushes") { it.text(0) }.single(),
                    )
                }
            }
        }
    }

    @Test fun drainReadsAutoExtractSettingChangedThroughAnotherVfsHandle(): Unit = runBlocking {
        withS324Vfs(root) { vfs, notes ->
            openChat().use { chat ->
                val ledger = seedLedger(chat)
                assertTrue(notes.isMemoryAutoExtractEnabled())
                DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, migrations).use { writer ->
                    writer.execute(
                        "INSERT INTO memory_config(key,value,updated_at) VALUES('auto_extract_frequency','off',?)",
                        listOf(SqlValue.Text("2026-12-03T00:00:00Z")),
                    )
                }
                S323GoalNetwork(emptyList()) {}.use { network ->
                    val worker = MainMemoryFlushWorker(ledger, notes, ProviderConfigResolver(), access(network), NoopLogger)
                    assertEquals(0, worker.drain(SESSION, selection()))
                    assertEquals(FlushRow("skipped", "", null, 0, 0), chat.flushRows().single())
                    assertEquals(0, network.requests)
                    assertEquals(0L, vfs.noteCount())
                    assertTrue(vfs.receipts().isEmpty())
                }
            }
        }
    }

    private fun openChat() = DatabaseFactory.openShared(root.resolve("chat.db"), SharedDatabase.CHAT_V2, migrations)

    private suspend fun seedLedger(chat: SqlDatabase, segmentCount: Int = 1): SqlChatCompactionStore {
        val ids = listOf("msg_flush_user0", "msg_flush_assistant0", "msg_flush_user1", "msg_flush_assistant1")
        val at = "2026-12-03T00:00:00Z"
        val messages = ids.mapIndexed { i, id ->
            ChatMessage(id, SESSION, if (i % 2 == 0) "user" else "assistant", listOf("blk_$id"), i + 1L)
        }
        val blocks = ids.map { id -> ChatBlock("blk_$id", id, "content", "success", 0L, BlockDetails(content = id)) }
        SqlChatRepository(chat).save(ChatConversation(ChatSession(SESSION, "chat", at, at), messages, blocks))
        val segments = listOf(
            MemoryFlushSegment(FIRST_SEGMENT, 0, FIRST_TRANSCRIPT),
            MemoryFlushSegment(SECOND_SEGMENT, 1, "second segment transcript " + "learning task ".repeat(6)),
        ).take(segmentCount)
        val ledger = SqlChatCompactionStore { chat }
        assertTrue(
            ledger.commit(
                ChatCompactionCommit(
                    sessionId = SESSION,
                    range = ChatCompactionRange(null, ids, ids.first(), ids[2]),
                    summary = ChatCompactionSummary("Stored conversation summary", "manual", false, false, "gpt-5.6", "cfg_goal"),
                    createdAtMillis = 50L,
                    memoryFlushSegments = segments,
                ),
            ),
        )
        return ledger
    }

    private fun SqlDatabase.flushRows() = query(
        """SELECT status,segment_text,extraction_json,facts_completed,attempt_count,activities_completed
            FROM chat_v2_compaction_memory_flushes ORDER BY segment_ordinal
        """.trimIndent(),
    ) { row -> FlushRow(row.text(0), row.text(1), if (row.isNull(2)) null else row.text(2), row.long(3), row.long(4), row.long(5)) }

    private fun SqlDatabase.logFolderTitles(noteId: String) = query(
        """SELECT f.title FROM folders f
            JOIN folder_items fi ON fi.folder_id=f.id AND fi.deleted_at IS NULL
            JOIN memory_config mc ON mc.key='memory_root_folder_id' AND mc.value=f.parent_id
            WHERE fi.item_id=? AND fi.item_type='note' AND f.deleted_at IS NULL
        """.trimIndent(),
        listOf(SqlValue.Text(noteId)),
    ) { it.text(0) }

    private fun localClock(local: String) = WallClock { LocalDateTime.parse(local).atZone(ZoneId.systemDefault()).toInstant() }

    private fun SqlDatabase.receipts() = query(
        "SELECT idempotency_key,note_id FROM memory_write_idempotency",
    ) { it.text(0) to it.text(1) }.toMap()

    private fun SqlDatabase.noteCount() = query("SELECT COUNT(*) FROM notes WHERE deleted_at IS NULL") { it.long(0) }.single()

    private fun access(network: S323GoalNetwork) =
        ProviderCallAccess({ error("host fixture must not read credentials") }, mainProviderAdapters(network, NoopLogger, false))

    private fun selection() =
        (ProviderRawConfigDecoder.decodeSelection(ProviderRawConfig(s323Model().route.literal())) as ProviderResult.Success)
            .value

    private fun receiptKey(segment: String) = "compaction_flush:$segment:fact:0"

    private fun activityKey(segment: String, ordinal: Int) = "compaction_flush:$segment:activity:$ordinal"

    private fun extraction(title: String, content: String) = """{"facts":[{"title":"$title","content":"$content"}],"activities":[]}"""

    private fun mixedExtraction(title: String, content: String, activity: String) =
        """{"facts":[{"title":"$title","content":"$content"}],"activities":["$activity"]}"""

    private fun SqlDatabase.uncleanCompletedCount() = query(
        """SELECT COUNT(*) FROM chat_v2_compaction_memory_flushes WHERE status='completed' AND
            (lease_owner IS NOT NULL OR lease_expires_at IS NOT NULL OR last_error IS NOT NULL OR completed_at IS NULL)
        """.trimIndent(),
    ) { it.long(0) }.single()

    private fun SqlDatabase.writeReceipts() = query(
        """SELECT idempotency_key,note_id,event,is_new,confidence,reason,resource_id,downgraded,created_at
            FROM memory_write_idempotency
        """.trimIndent(),
    ) { row ->
        row.text(0) to WriteReceipt(
            row.text(1),
            row.text(2),
            row.long(3),
            row.double(4),
            row.text(5),
            if (row.isNull(6)) null else row.text(6),
            row.long(7),
            row.long(8),
        )
    }.toMap()

    private data class WriteReceipt(
        val noteId: String,
        val event: String,
        val isNew: Long,
        val confidence: Double,
        val reason: String,
        val resourceId: String?,
        val downgraded: Long,
        val createdAt: Long,
    )

    private data class BeforeRestart(val fact: MemoryNote, val log: MemoryNote, val receipts: Map<String, WriteReceipt>)

    private data class FlushRow(
        val status: String,
        val transcript: String,
        val extraction: String?,
        val facts: Long,
        val attempts: Long,
        val activities: Long = 0,
    )

    private companion object {
        const val SESSION = "sess_s324_recovery"
        const val FIRST_SEGMENT = "seg_s324_first"
        const val SECOND_SEGMENT = "seg_s324_second"
        const val FIRST_TRANSCRIPT = "First frozen transcript remains in the ledger until a note is confirmed."
        const val FIRST_TITLE = "First learning preference"
        const val FIRST_CONTENT = "indigo memory signal"
        const val SECOND_TITLE = "Second learning preference"
        const val SECOND_CONTENT = "cobalt memory signal"
        const val ACTIVITY_A = "完成活动 A"
        const val ACTIVITY_B = "完成活动 B"
    }
}
