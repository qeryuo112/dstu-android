package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ActiveChatCompaction
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.BlockTiming
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatCompactionCommit
import com.deepstudent.features.chat.api.ChatCompactionReceipt
import com.deepstudent.features.chat.api.ChatMemoryFlushLedger
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.PendingMemoryFlush
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

/** chat_v2 compaction and runtime flush-ledger owner. No schema migration or sync-wire change. */
class SqlChatCompactionStore(private val database: () -> SqlDatabase) : ChatMemoryFlushLedger {
    suspend fun commit(request: ChatCompactionCommit): Boolean = write { persist(request) != null }

    /** Read back through the same writer so no later edit can be mistaken for our commit. */
    suspend fun commitAndCapture(request: ChatCompactionCommit, expectedRevision: String): ChatCompactionReceipt? = write {
        if (chatHistoryRevision(request.sessionId) != expectedRevision || hasLiveChatGeneration(request.sessionId)) return@write null
        val id = persist(request) ?: return@write null
        val history = checkNotNull(readChatContextHistory(request.sessionId))
        check(history.compaction?.id == id) { "compaction readback did not select the committed record" }
        ChatCompactionReceipt(expectedRevision, history)
    }

    private suspend fun <T> write(action: SqlOperations.() -> T): T = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        database().transaction {
            active.ensureActive()
            action().also { active.ensureActive() }
        }
    }

    private fun SqlOperations.persist(request: ChatCompactionCommit): String? {
        val range = validateRange(request) ?: return null
        val record = CompactionWrite(request, range)
        insertSummary(record)
        insertRecord(record)
        range.prior?.let { updateSummaryActive(it.summaryMessageId, request.sessionId, false) }
        execute(
            "UPDATE chat_v2_sessions SET last_compaction_id=?,updated_at=? WHERE id=?",
            listOf(text(record.id), text(record.timestamp), text(request.sessionId)),
        )
        enqueueFlush(record)
        return record.id
    }

    private fun SqlReadOperations.validateRange(request: ChatCompactionCommit): CompactionWriteRange? {
        val conversation = readChat(request.sessionId) ?: return null
        conversation.session.requireWritable()
        val prior = activeChatCompaction(conversation.session)
        val currentIds = conversation.messages.map(ChatMessage::id)
        val range = request.range
        if (currentIds != range.expectedMessageIds || prior?.id != range.expectedActiveCompactionId) return null
        if (request.memoryFlushSegments.any { it.text.isBlank() }) return null
        val summaries = conversation.blocks.filter { it.type == COMPACTION_SUMMARY_BLOCK }.mapTo(hashSetOf(), ChatBlock::messageId)
        val raw = conversation.messages.filter { it.storage.deletedAt == null && it.id !in summaries }
        val start = raw.indexOfFirst { it.id == range.startMessageId }
        val end = raw.indexOfFirst { it.id == range.endExclusiveMessageId }
        if (start < 0 || end <= start) return null
        return CompactionWriteRange(prior, raw[end].timestamp, end - start, raw.size - end)
    }

    private fun SqlOperations.insertSummary(record: CompactionWrite) {
        val request = record.request
        putMessage(
            ChatMessage(record.summaryMessageId, request.sessionId, "assistant", listOf(record.summaryBlockId), request.createdAtMillis),
        )
        putBlock(
            ChatBlock(
                id = record.summaryBlockId,
                messageId = record.summaryMessageId,
                type = COMPACTION_SUMMARY_BLOCK,
                status = "success",
                blockIndex = 0,
                details = BlockDetails(content = request.summary.text, toolOutput = record.metadata()),
                timing = BlockTiming(request.createdAtMillis, request.createdAtMillis, request.createdAtMillis),
            ),
            request.sessionId,
        )
    }

    private fun SqlOperations.insertRecord(record: CompactionWrite) {
        val request = record.request
        val boundary = request.range.endExclusiveMessageId
        val summary = request.summary
        execute(
            """INSERT INTO chat_v2_compactions(
                id,session_id,summary_message_id,tail_start_message_id,tail_start_time_created,reason,is_auto,is_overflow,
                model_id,model_config_id,previous_compaction_id,range_start_message_id,range_end_message_id,
                compacted_message_count,created_at,updated_at
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent(),
            listOf(
                text(record.id), text(request.sessionId), text(record.summaryMessageId), text(boundary),
                integer(record.range.tailTimestamp), text(summary.reason), integer(if (summary.automatic) 1L else 0L),
                integer(if (summary.reason == "overflow") 1L else 0L), text(summary.modelId), text(summary.modelConfigId),
                text(request.range.expectedActiveCompactionId), text(request.range.startMessageId), text(boundary),
                integer(record.range.compactedCount.toLong()), integer(request.createdAtMillis), text(record.timestamp),
            ),
        )
    }

    private fun SqlOperations.enqueueFlush(record: CompactionWrite) {
        ensureLedger(this)
        val request = record.request
        for (segment in request.memoryFlushSegments) {
            execute(
                """INSERT OR IGNORE INTO $LEDGER(
                    segment_id,compaction_id,session_id,segment_ordinal,segment_text,extraction_json,
                    facts_completed,activities_completed,status,created_at,updated_at
                ) VALUES(?,?,?,?,?,NULL,0,0,'pending',?,?)
                """.trimIndent(),
                listOf(
                    text(segment.segmentId),
                    text(record.id),
                    text(request.sessionId),
                    integer(segment.ordinal.toLong()),
                    text(segment.text),
                    integer(request.createdAtMillis),
                    integer(request.createdAtMillis),
                ),
            )
        }
    }

    override suspend fun claimNext(sessionId: String?, workerId: String, nowMillis: Long): PendingMemoryFlush? =
        withContext(Dispatchers.IO) {
            require(workerId.isNotBlank())
            database().transaction {
                ensureLedger(this)
                val selected = query(
                    """SELECT c.segment_id FROM $LEDGER c
                    WHERE (? IS NULL OR c.session_id=?) AND
                      (c.status='pending' OR (c.status='processing' AND COALESCE(c.lease_expires_at,0)<=?))
                      AND NOT EXISTS (
                        SELECT 1 FROM $LEDGER e WHERE e.session_id=c.session_id AND e.status NOT IN ('completed','skipped')
                          AND (e.created_at<c.created_at OR (e.created_at=c.created_at AND e.compaction_id<c.compaction_id)
                            OR (e.created_at=c.created_at AND e.compaction_id=c.compaction_id AND e.segment_ordinal<c.segment_ordinal))
                      )
                    ORDER BY c.created_at,c.compaction_id,c.segment_ordinal,c.segment_id LIMIT 1
                    """.trimIndent(),
                    listOf(text(sessionId), text(sessionId), integer(nowMillis)),
                ) { it.text(0) }.singleOrNull() ?: return@transaction null
                execute(
                    """UPDATE $LEDGER SET status='processing',lease_owner=?,lease_expires_at=?,attempt_count=attempt_count+1,
                        updated_at=?,last_error=NULL WHERE segment_id=? AND
                        (status='pending' OR (status='processing' AND COALESCE(lease_expires_at,0)<=?))
                    """.trimIndent(),
                    listOf(text(workerId), integer(nowMillis + LEASE_MILLIS), integer(nowMillis), text(selected), integer(nowMillis)),
                )
                query(
                    """SELECT segment_id,compaction_id,session_id,segment_ordinal,segment_text,extraction_json,
                        facts_completed,activities_completed FROM $LEDGER
                        WHERE segment_id=? AND status='processing' AND lease_owner=?
                    """.trimIndent(),
                    listOf(text(selected), text(workerId)),
                    ::pendingRow,
                ).singleOrNull()
            }
        }

    override suspend fun saveExtraction(segmentId: String, workerId: String, json: String, nowMillis: Long): Boolean = updateOwned(
        """UPDATE $LEDGER SET extraction_json=?,updated_at=?,lease_expires_at=?
                WHERE segment_id=? AND status='processing' AND lease_owner=?
        """.trimIndent(),
        listOf(text(json), integer(nowMillis), integer(nowMillis + LEASE_MILLIS), text(segmentId), text(workerId)),
    )

    override suspend fun updateProgress(segmentId: String, workerId: String, facts: Int, activities: Int, nowMillis: Long): Boolean {
        require(facts >= 0 && activities >= 0)
        return updateOwned(
            """UPDATE $LEDGER SET facts_completed=?,activities_completed=?,updated_at=?,lease_expires_at=?
                WHERE segment_id=? AND status='processing' AND lease_owner=?
            """.trimIndent(),
            listOf(
                integer(facts.toLong()),
                integer(activities.toLong()),
                integer(nowMillis),
                integer(nowMillis + LEASE_MILLIS),
                text(segmentId),
                text(workerId),
            ),
        )
    }

    override suspend fun complete(segmentId: String, workerId: String, nowMillis: Long): Boolean = updateOwned(
        """UPDATE $LEDGER SET status='completed',lease_owner=NULL,lease_expires_at=NULL,last_error=NULL,
            segment_text='',extraction_json=NULL,updated_at=?,completed_at=?
            WHERE segment_id=? AND status='processing' AND lease_owner=?
        """.trimIndent(),
        listOf(integer(nowMillis), integer(nowMillis), text(segmentId), text(workerId)),
    )

    override suspend fun release(segmentId: String, workerId: String, errorCode: String, nowMillis: Long): Boolean {
        require(ERROR_CODE.matches(errorCode))
        return updateOwned(
            """UPDATE $LEDGER SET lease_owner=NULL,lease_expires_at=?,last_error=?,updated_at=?
                WHERE segment_id=? AND status='processing' AND lease_owner=?
            """.trimIndent(),
            listOf(integer(nowMillis + RETRY_MILLIS), text(errorCode), integer(nowMillis), text(segmentId), text(workerId)),
        )
    }

    override suspend fun skipPending(sessionId: String?, reason: String, nowMillis: Long): Int = withContext(Dispatchers.IO) {
        require(ERROR_CODE.matches(reason))
        database().transaction {
            ensureLedger(this)
            query(
                """SELECT COUNT(*) FROM $LEDGER WHERE (? IS NULL OR session_id=?) AND
                    (status='pending' OR (status='processing' AND COALESCE(lease_expires_at,0)<=?))
                """.trimIndent(),
                listOf(text(sessionId), text(sessionId), integer(nowMillis)),
            ) { it.long(0) }.single().toInt().also { count ->
                execute(
                    """UPDATE $LEDGER SET status='skipped',lease_owner=NULL,lease_expires_at=NULL,last_error=?,segment_text='',
                        extraction_json=NULL,updated_at=?,completed_at=? WHERE (? IS NULL OR session_id=?) AND
                        (status='pending' OR (status='processing' AND COALESCE(lease_expires_at,0)<=?))
                    """.trimIndent(),
                    listOf(text(reason), integer(nowMillis), integer(nowMillis), text(sessionId), text(sessionId), integer(nowMillis)),
                )
            }
        }
    }

    private suspend fun updateOwned(sql: String, args: List<SqlValue>): Boolean = withContext(Dispatchers.IO) {
        database().transaction {
            ensureLedger(this)
            execute(sql, args)
            query("SELECT changes()") { it.long(0) }.single() == 1L
        }
    }

    private fun SqlOperations.updateSummaryActive(summaryMessageId: String, sessionId: String, active: Boolean) {
        readChatMessageBlocks(summaryMessageId, sessionId).filter { it.type == COMPACTION_SUMMARY_BLOCK }.forEach { block ->
            val old = block.details.toolOutput as? JsonValue.Object ?: JsonValue.Object.EMPTY
            val updated = JsonValue.Object.from(old.asMap() + ("isActive" to JsonValue.bool(active)))
            execute("UPDATE chat_v2_blocks SET tool_output_json=? WHERE id=?", listOf(json(updated), text(block.id)))
        }
    }

    private fun ensureLedger(tx: SqlOperations) {
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $LEDGER(
                segment_id TEXT PRIMARY KEY,compaction_id TEXT NOT NULL,session_id TEXT NOT NULL,
                segment_ordinal INTEGER NOT NULL DEFAULT 0,segment_text TEXT NOT NULL,extraction_json TEXT,
                facts_completed INTEGER NOT NULL DEFAULT 0,activities_completed INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','processing','completed','skipped')),
                lease_owner TEXT,lease_expires_at INTEGER,last_error TEXT,attempt_count INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL,completed_at INTEGER,
                FOREIGN KEY(compaction_id) REFERENCES chat_v2_compactions(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        val columns = tx.query("SELECT name FROM pragma_table_info('$LEDGER')") { it.text(0) }.toSet()
        if ("segment_ordinal" !in columns) {
            tx.execute("ALTER TABLE $LEDGER ADD COLUMN segment_ordinal INTEGER NOT NULL DEFAULT 0")
            tx.execute(
                """UPDATE $LEDGER SET segment_ordinal=(SELECT COUNT(*) FROM $LEDGER prior
                    WHERE prior.compaction_id=$LEDGER.compaction_id AND
                    (prior.created_at<$LEDGER.created_at OR (prior.created_at=$LEDGER.created_at AND prior.rowid<$LEDGER.rowid)))
                """.trimIndent(),
            )
        }
        tx.execute("CREATE INDEX IF NOT EXISTS idx_chat_v2_compaction_memory_flush_pending ON $LEDGER(session_id,status,created_at)")
        tx.execute("CREATE INDEX IF NOT EXISTS idx_chat_v2_compaction_memory_flush_compaction ON $LEDGER(compaction_id)")
        tx.execute(
            "CREATE INDEX IF NOT EXISTS idx_chat_v2_compaction_memory_flush_order ON $LEDGER(session_id,created_at,compaction_id,segment_ordinal,status)",
        )
    }

    private fun pendingRow(row: SqlRow) = PendingMemoryFlush(
        row.text(0),
        row.text(1),
        row.text(2),
        row.long(3).toInt(),
        row.text(4),
        if (row.isNull(5)) null else row.text(5),
        row.long(6).toInt(),
        row.long(7).toInt(),
    )

    private class CompactionWriteRange(
        val prior: ActiveChatCompaction?,
        val tailTimestamp: Long,
        val compactedCount: Int,
        val tailCount: Int,
    )

    private class CompactionWrite(val request: ChatCompactionCommit, val range: CompactionWriteRange) {
        val id = "cmp_${UUID.randomUUID()}"
        val summaryMessageId = "msg_${UUID.randomUUID()}"
        val summaryBlockId = "blk_${UUID.randomUUID()}"
        val timestamp = Instant.ofEpochMilli(request.createdAtMillis).toString()

        fun metadata(): JsonValue.Object {
            val source = request.range
            val summary = request.summary
            return JsonValue.Object.Builder()
                .put("sessionId", request.sessionId).put("compactionId", id)
                .put("previousCompactionId", source.expectedActiveCompactionId?.let(JsonValue::text) ?: JsonValue.Null)
                .put("reason", summary.reason).put("createdAt", request.createdAtMillis)
                .put("rangeStartMessageId", source.startMessageId).put("rangeEndMessageId", source.endExclusiveMessageId)
                .put("tailStartMessageId", source.endExclusiveMessageId).put("compactedMessageCount", range.compactedCount)
                .put("tailMessageCount", range.tailCount).put("summaryDegraded", summary.degraded)
                .put("modelId", summary.modelId).put("modelConfigId", summary.modelConfigId).put("isActive", true)
                .build()
        }
    }

    private companion object {
        const val LEDGER = "chat_v2_compaction_memory_flushes"
        const val LEASE_MILLIS = 15 * 60 * 1000L
        const val RETRY_MILLIS = 30 * 1000L
        val ERROR_CODE = Regex("[A-Z][A-Z0-9_]{0,63}")
        const val COMPACTION_SUMMARY_BLOCK = "compaction_summary"
    }
}
