package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.api.ChatSessionIds
import com.deepstudent.features.chat.api.ChatSessionListPort
import com.deepstudent.features.chat.api.ChatSessionPage
import com.deepstudent.features.chat.api.ChatSessionSummary
import com.deepstudent.features.chat.api.ChatSessionTitles
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/** Bounded, stable session page over the frozen `chat_v2_sessions` table. */
class SqlChatSessionList(private val database: () -> SqlDatabase, private val logger: Logger = NoopLogger) : ChatSessionListPort {
    override suspend fun list(limit: Int, cursor: String?): ChatSessionPage = withContext(Dispatchers.IO) {
        require(limit in 1..ChatSessionListPort.MAX_LIMIT) { "invalid chat session page size" }
        val after = cursor?.let(ChatSessionCursor::decode)
        val correlation = CorrelationId.parse(UUID.randomUUID().toString())
        val started = System.nanoTime()
        try {
            val page = database().readSnapshot { readPage(limit, after) }
            trace("completed", started, correlation, page.sessions.size)
            page
        } catch (cancelled: CancellationException) {
            trace("cancelled", started, correlation, 0)
            throw cancelled
        } catch (failure: Exception) {
            trace("rejected", started, correlation, 0)
            throw failure
        }
    }

    private fun SqlReadOperations.readPage(limit: Int, after: ChatSessionCursor?): ChatSessionPage {
        val rows = query(pageSql(after != null), pageArguments(limit, after), ::sessionRow)
            .filter { ChatSessionIds.isReadable(it.sessionId) }
        val fallbacks = fallbackTitles(rows.map(SessionRow::sessionId))
        val summaries = rows.map {
            ChatSessionSummary(it.sessionId, ChatSessionTitles.display(it.title, fallbacks[it.sessionId]), it.createdAt, it.updatedAt)
        }
        val next = rows.takeIf { it.size == limit }?.lastOrNull()?.let { ChatSessionCursor(it.updatedAt, it.sessionId).encode() }
        return ChatSessionPage(summaries, next)
    }

    private fun pageArguments(limit: Int, after: ChatSessionCursor?): List<SqlValue> {
        val boundary = after?.let { listOf(text(it.updatedAt), text(it.updatedAt), text(it.sessionId)) }.orEmpty()
        return boundary + SqlValue.Integer(limit.toLong())
    }

    /** The first visible content block of the first message, bounded to the listed page. */
    private fun SqlReadOperations.fallbackTitles(sessionIds: List<String>): Map<String, String> {
        if (sessionIds.isEmpty()) return emptyMap()
        val marks = sessionIds.joinToString(separator = ",") { "?" }
        return query(
            """SELECT m.session_id,b.content FROM chat_v2_messages m JOIN chat_v2_blocks b ON b.message_id=m.id
               WHERE m.id=(SELECT id FROM chat_v2_messages first_message WHERE first_message.session_id=m.session_id
                   AND first_message.deleted_at IS NULL ORDER BY first_message.timestamp ASC,first_message.rowid ASC LIMIT 1)
               AND m.session_id IN ($marks) AND b.deleted_at IS NULL AND b.block_type='content'
               ORDER BY b.block_index ASC""",
            sessionIds.map(::text),
        ) { it.text(0) to if (it.isNull(1)) "" else it.text(1) }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, values) -> values.first() }
    }

    private fun sessionRow(row: SqlRow) = SessionRow(
        sessionId = row.text(0),
        title = if (row.isNull(1)) null else row.text(1),
        createdAt = if (row.isNull(2)) "" else row.text(2),
        updatedAt = row.text(3),
    )

    private fun trace(outcome: String, started: Long, correlation: CorrelationId, count: Int) {
        val fields = JsonValue.Object.Builder().put("owner", "chat/sessions").put("stage", "list").put("outcome", outcome)
            .put("count", count).put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L).build()
        runCatching { logger.log(LogRecord(LogLevel.INFO, "chat.sessions.list", correlationId = correlation, fields = fields)) }
    }

    private data class SessionRow(val sessionId: String, val title: String?, val createdAt: String, val updatedAt: String)

    private companion object {
        const val BASE = """SELECT id,title,created_at,COALESCE(updated_at,'') FROM chat_v2_sessions
            WHERE persist_status='active' AND deleted_at IS NULL AND length(id)<=128
            AND (id GLOB 'sess_[A-Za-z0-9_-]*' OR id GLOB 'agent_[A-Za-z0-9_-]*' OR id GLOB 'subagent_[A-Za-z0-9_-]*')"""
        const val AFTER = " AND (COALESCE(updated_at,'')<? OR (COALESCE(updated_at,'')=? AND id<?))"
        const val ORDER = " ORDER BY COALESCE(updated_at,'') DESC, id DESC LIMIT ?"

        fun pageSql(paged: Boolean): String = BASE + (if (paged) AFTER else "") + ORDER
    }
}

/** Opaque page boundary; it carries only the ordering key, never message content. */
internal data class ChatSessionCursor(val updatedAt: String, val sessionId: String) {
    fun encode(): String = JsonValue.Object.Builder().put("updatedAt", updatedAt).put("sessionId", sessionId).build().canonical()

    companion object {
        fun decode(value: String): ChatSessionCursor {
            val row = runCatching { JsonValue.parseObject(value) }.getOrNull()
                ?: throw IllegalArgumentException("invalid chat session cursor")
            return ChatSessionCursor(JsonFields.string(row, "updatedAt"), JsonFields.string(row, "sessionId"))
        }
    }
}
