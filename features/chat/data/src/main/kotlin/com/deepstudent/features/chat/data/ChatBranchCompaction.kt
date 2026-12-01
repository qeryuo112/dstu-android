package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ActiveChatCompaction
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import java.time.Instant
import java.util.UUID

internal fun SqlReadOperations.activeChatCompaction(session: com.deepstudent.features.chat.api.ChatSession): ActiveChatCompaction? {
    val pointer = session.storage.lastCompactionId ?: return null
    val args = listOf(text(session.id))
    return if (pointer.isEmpty()) {
        query("$LIVE_COMPACTIONS ORDER BY created_at DESC LIMIT 1", args, ::compactionRow).singleOrNull()
    } else {
        query("$LIVE_COMPACTIONS AND id=?", args + text(pointer), ::compactionRow).singleOrNull()
    }
}

internal fun ActiveChatCompaction.additionalSummary(history: ChatConversation, cutId: String): String? {
    val ids = history.messages.takeWhile { it.id != cutId }.mapTo(hashSetOf()) { it.id }
    ids += cutId
    val boundary = if (summaryMessageId == tailStartMessageId) rangeEndMessageId else tailStartMessageId
    if (boundary !in ids || summaryMessageId in ids) return null
    return summaryMessageId
}

internal fun SqlOperations.copyBranchCompaction(
    source: ActiveChatCompaction,
    branch: ChatConversation,
    ids: Map<String, String>,
    at: Instant,
) {
    val summary = ids[source.summaryMessageId] ?: return
    val end = source.rangeEndMessageId?.let(ids::get)
    val tail = if (source.summaryMessageId == source.tailStartMessageId) summary.takeIf { end != null } else ids[source.tailStartMessageId]
    if (tail == null) return
    val id = "cmp_${UUID.randomUUID()}"
    execute(
        """INSERT INTO chat_v2_compactions(id,session_id,summary_message_id,tail_start_message_id,tail_start_time_created,
            reason,is_auto,is_overflow,model_id,model_config_id,range_start_message_id,range_end_message_id,
            compacted_message_count,created_at,updated_at)
            SELECT ?,?,?,?,tail_start_time_created,'branch',0,is_overflow,model_id,model_config_id,?,?,compacted_message_count,?,?
            FROM chat_v2_compactions WHERE id=?
        """.trimIndent(),
        listOf(
            text(id), text(branch.session.id), text(summary), text(tail), text(sourceRangeStart(source.id)?.let(ids::get)),
            text(end), integer(at.toEpochMilli()), text(at.toString()), text(source.id),
        ),
    )
    execute("UPDATE chat_v2_sessions SET last_compaction_id=? WHERE id=?", listOf(text(id), text(branch.session.id)))
    val summaryInfo = BranchSummary(id, branch.session.id, tail, sourceRangeStart(source.id)?.let(ids::get), end)
    branch.blocks.filter { it.messageId == summary && it.type == "compaction_summary" }.forEach { block ->
        val meta = block.details.toolOutput ?: JsonValue.Object.EMPTY
        if (meta is JsonValue.Object) {
            val updated = JsonValue.Object.from(meta.asMap() - COMPACTION_OLD_KEYS + summaryInfo.metadata())
            execute("UPDATE chat_v2_blocks SET tool_output_json=? WHERE id=?", listOf(json(updated), text(block.id)))
        }
    }
}

internal fun SqlOperations.invalidateRewoundCompaction(history: ChatConversation, targetId: String, removed: List<String>, at: Instant) {
    val record = activeChatCompaction(history.session) ?: return
    if (record.survivesRewind(history, targetId, removed)) return
    execute(
        "UPDATE chat_v2_sessions SET last_compaction_id=NULL,updated_at=? WHERE id=?",
        listOf(text(at.toString()), text(history.session.id)),
    )
    history.blocks.filter { it.messageId == record.summaryMessageId && it.type == "compaction_summary" }.forEach { block ->
        val meta = block.details.toolOutput ?: JsonValue.Object.EMPTY
        if (meta is JsonValue.Object) {
            val updated = JsonValue.Object.from(meta.asMap() + ("isActive" to JsonValue.Bool(false)))
            execute("UPDATE chat_v2_blocks SET tool_output_json=? WHERE id=?", listOf(json(updated), text(block.id)))
        }
    }
}

private fun ActiveChatCompaction.survivesRewind(history: ChatConversation, targetId: String, removed: List<String>): Boolean {
    val boundary = if (summaryMessageId == tailStartMessageId) rangeEndMessageId else tailStartMessageId
    val atTarget = history.messages.indexOfFirst { it.id == targetId }
    val atBoundary = history.messages.indexOfFirst { it.id == boundary && it.storage.deletedAt == null }
    return atBoundary >= 0 && atTarget > atBoundary && summaryMessageId !in removed
}

private fun SqlReadOperations.sourceRangeStart(id: String) =
    query("SELECT range_start_message_id FROM chat_v2_compactions WHERE id=?", listOf(text(id))) {
        if (it.isNull(0)) null else it.text(0)
    }.single()

private fun compactionRow(row: com.deepstudent.platform.database.SqlRow) = ActiveChatCompaction(
    row.text(0),
    row.text(1),
    row.text(2),
    if (row.isNull(3)) null else row.text(3),
)

private data class BranchSummary(val id: String, val sessionId: String, val tail: String, val start: String?, val end: String?) {
    fun metadata() = JsonValue.Object.Builder().put("sessionId", sessionId).put("compactionId", id)
        .putNull("previousCompactionId").put("reason", "branch").put("tailStartMessageId", tail)
        .put("rangeStartMessageId", start?.let(JsonValue::text) ?: JsonValue.Null)
        .put("rangeEndMessageId", end?.let(JsonValue::text) ?: JsonValue.Null).build().asMap()
}

private const val LIVE_COMPACTIONS = """SELECT id,summary_message_id,tail_start_message_id,range_end_message_id
    FROM chat_v2_compactions WHERE session_id=? AND deleted_at IS NULL"""
private val COMPACTION_OLD_KEYS = setOf("tokensBefore", "tokensAfter", "tailMessageCount")
