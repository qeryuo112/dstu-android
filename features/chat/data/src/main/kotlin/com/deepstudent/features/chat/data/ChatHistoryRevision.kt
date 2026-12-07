package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.chatConflict
import com.deepstudent.features.chat.api.chatInvalidOperation
import com.deepstudent.features.chat.api.chatMissingMessage
import com.deepstudent.platform.database.SqlReadOperations
import java.security.MessageDigest

internal fun SqlReadOperations.chatHistoryRevision(sessionId: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (sql in revisionQueries) {
        query(sql, listOf(text(sessionId))) { row ->
            digest.update(row.text(0).encodeToByteArray())
            digest.update(0)
        }
        digest.update(1)
    }
    return Digests.toHex(digest.digest())
}

internal fun SqlReadOperations.requireCurrent(target: ChatMessageTarget) = requireChatRevision(target.sessionId, target.revision)

internal fun SqlReadOperations.requireChatRevision(sessionId: String, revision: String) {
    if (chatHistoryRevision(sessionId) != revision) chatConflict("CHAT_HISTORY_CONFLICT", "chat history changed; reload and try again")
}

internal fun ChatSession.requireWritable() {
    val metadata = details.metadata as? JsonValue.Object
    if (mode == "subagent" || metadata?.get("is_subagent") == JsonValue.Bool(true)) {
        chatInvalidOperation("CHAT_READ_ONLY", "subagent chat is read-only")
    }
    if (persistStatus != "active" || storage.deletedAt != null) chatInvalidOperation("CHAT_NOT_ACTIVE", "chat is not active")
}

internal fun List<ChatMessage>.requireOwnedMessage(target: ChatMessageTarget): ChatMessage =
    firstOrNull { it.id == target.messageId && it.sessionId == target.sessionId && it.storage.deletedAt == null } ?: chatMissingMessage()

private val revisionQueries = listOf(
    """SELECT json_array(mode,title,description,summary_hash,metadata_json,group_id,title_locked,created_at,
        updated_at,persist_status,workspace_id,device_id,local_version,deleted_at,tags_hash,last_compaction_id)
        FROM chat_v2_sessions WHERE id=?
    """.trimIndent(),
    """SELECT json_array(id,role,block_ids_json,timestamp,persistent_stable_id,parent_id,supersedes,meta_json,
        attachments_json,variants_json,active_variant_id,shared_context_json,device_id,local_version,updated_at,deleted_at)
        FROM chat_v2_messages WHERE session_id=? ORDER BY timestamp,rowid
    """.trimIndent(),
    """SELECT json_array(b.id,b.message_id,b.block_type,b.status,b.block_index,b.content,b.tool_name,b.tool_input_json,
        b.tool_output_json,b.citations_json,b.error,b.started_at,b.ended_at,b.variant_id,b.first_chunk_at,
        b.device_id,b.local_version,b.updated_at,b.deleted_at,b.compacted_at,b.llm_content,b.tool_call_id,b.round_text)
        FROM chat_v2_blocks b JOIN chat_v2_messages m ON m.id=b.message_id WHERE m.session_id=? ORDER BY b.id
    """.trimIndent(),
    """SELECT json_array(a.id,a.message_id,a.name,a.type,a.mime_type,a.size,a.status,a.preview_url,a.storage_path,
        a.error,a.content_hash,a.created_at,a.block_id,a.updated_at,a.deleted_at)
        FROM chat_v2_attachments a JOIN chat_v2_messages m ON m.id=a.message_id WHERE m.session_id=? ORDER BY a.id
    """.trimIndent(),
    """SELECT json_array(chat_params_json,features_json,mode_state_json,active_skill_ids_json,loaded_skill_ids_json,
        skill_state_json,memory_enabled)
        FROM chat_v2_session_state WHERE session_id=?
    """.trimIndent(),
    """SELECT json_array(id,summary_message_id,tail_start_message_id,tail_start_time_created,is_overflow,model_id,
        model_config_id,range_start_message_id,range_end_message_id,compacted_message_count,created_at,deleted_at)
        FROM chat_v2_compactions WHERE session_id=? ORDER BY id
    """.trimIndent(),
)
