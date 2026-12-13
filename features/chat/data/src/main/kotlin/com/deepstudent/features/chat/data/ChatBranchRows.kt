package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.backend.application.ChatBranchPlan
import com.deepstudent.features.chat.backend.application.ChatSessionSkillProjection
import com.deepstudent.features.chat.backend.application.ChatSkillProjection
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import java.util.UUID

internal fun SqlReadOperations.branchAttachmentIds(messageIds: Set<String>): Map<String, Map<String, String>> =
    messageIds.associateWith { messageId ->
        query("SELECT id FROM chat_v2_attachments WHERE message_id=? AND deleted_at IS NULL ORDER BY id", listOf(text(messageId))) {
            it.text(0)
        }.associateWith { "att_${UUID.randomUUID()}" }
    }

internal fun SqlReadOperations.branchAttachmentRows(messageIds: Set<String>): List<ChatBranchAttachmentRow> =
    messageIds.flatMap { messageId ->
        query(
            """SELECT id,message_id,size,status,storage_path,content_hash,deleted_at FROM chat_v2_attachments
            WHERE message_id=? AND deleted_at IS NULL ORDER BY id
            """.trimIndent(),
            listOf(text(messageId)),
        ) { row ->
            ChatBranchAttachmentRow(
                id = row.text(0),
                messageId = row.text(1),
                size = row.long(2),
                status = row.text(3),
                storagePath = row.nullableText(4),
                contentHash = row.nullableText(5),
                deletedAt = row.nullableText(6),
            )
        }
    }

internal fun SqlOperations.writeBranch(
    plan: ChatBranchPlan,
    attachmentIds: Map<String, Map<String, String>>,
    paths: Map<String, String>,
): Map<String, String> {
    val conversation = plan.conversation
    putSession(conversation.session)
    val byId = conversation.messages.associateBy { it.id }
    for ((old, new) in plan.ids.messages) {
        val mapped = attachmentIds.getValue(old)
        val message = byId.getValue(new)
        val payload = message.payload.copy(attachments = remapAttachmentIds(message.payload.attachments, mapped, paths))
        putMessage(message.copy(payload = payload))
    }
    conversation.blocks.forEach { putBranchBlock(it, conversation.session.id) }
    for ((old, new) in plan.ids.messages) {
        for ((previous, current) in attachmentIds.getValue(old)) {
            copyBranchAttachment(previous, current, new, plan.ids.blocks, paths[previous])
        }
    }
    return attachmentIds.values.flatMap { it.entries }.associate { it.key to it.value }
}

private fun SqlOperations.putBranchBlock(block: ChatBlock, sessionId: String) {
    putBlock(block, sessionId)
    val replay = block.storage
    if (replay.llmContent != null || replay.toolCallId != null || replay.roundText != null) {
        execute(
            "UPDATE chat_v2_blocks SET llm_content=?,tool_call_id=?,round_text=? WHERE id=?",
            listOf(text(replay.llmContent), text(replay.toolCallId), text(replay.roundText), text(block.id)),
        )
    }
}

private fun remapAttachmentIds(value: JsonValue?, ids: Map<String, String>, paths: Map<String, String>): JsonValue? {
    val array = value as? JsonValue.Array ?: return value
    return JsonValue.array(
        array.values.map { entry ->
            val row = entry as? JsonValue.Object ?: return@map entry
            val sourceId = (row["id"] as? JsonValue.Text)?.value ?: return@map row
            val id = ids[sourceId] ?: return@map row
            val values = row.asMap().toMutableMap()
            values["id"] = JsonValue.text(id)
            paths[sourceId]?.let { path ->
                if (row.containsKey("storagePath")) values["storagePath"] = JsonValue.text(path)
                if (row.containsKey("storage_path")) values["storage_path"] = JsonValue.text(path)
            }
            JsonValue.Object.from(values)
        },
    )
}

private fun SqlOperations.copyBranchAttachment(
    old: String,
    new: String,
    owner: String,
    blocks: Map<String, String>,
    storagePath: String?,
) {
    val row = query("SELECT block_id,storage_path FROM chat_v2_attachments WHERE id=?", listOf(text(old))) {
        it.nullableText(0) to it.nullableText(1)
    }.single()
    execute(
        """INSERT INTO chat_v2_attachments(id,message_id,name,type,mime_type,size,status,preview_url,storage_path,error,
            content_hash,created_at,block_id,updated_at)
            SELECT ?,?,name,type,mime_type,size,status,preview_url,?,error,content_hash,created_at,?,updated_at
            FROM chat_v2_attachments WHERE id=?
        """.trimIndent(),
        listOf(text(new), text(owner), text(storagePath ?: row.second), text(row.first?.let(blocks::get)), text(old)),
    )
}

internal fun SqlOperations.copyBranchSessionState(source: String, branch: String, time: String) {
    val rows = query(
        """SELECT skill_state_json,active_skill_ids_json,loaded_skill_ids_json FROM chat_v2_session_state WHERE session_id=?""",
        listOf(text(source)),
    ) { (0..2).map(it::nullableText) }.singleOrNull() ?: return
    val projection = ChatSessionSkillProjection.branch(
        rows[0].parsed() as? JsonValue.Object,
        rows[1].parsed() as? JsonValue.Array,
        rows[2].parsed() as? JsonValue.Array,
    )
    execute(
        """INSERT INTO chat_v2_session_state(session_id,chat_params_json,features_json,mode_state_json,active_skill_ids_json,
            loaded_skill_ids_json,skill_state_json,updated_at)
            SELECT ?,chat_params_json,features_json,mode_state_json,?,?,?,? FROM chat_v2_session_state WHERE session_id=?
        """.trimIndent(),
        listOf(text(branch)) + projection.fields() + listOf(text(time), text(source)),
    )
}

internal fun SqlOperations.writeSelectedSkills(sessionId: String, projection: ChatSkillProjection, time: String) {
    execute(
        """INSERT INTO chat_v2_session_state(session_id,active_skill_ids_json,loaded_skill_ids_json,skill_state_json,updated_at)
            VALUES(?,?,?,?,?) ON CONFLICT(session_id) DO UPDATE SET active_skill_ids_json=excluded.active_skill_ids_json,
            loaded_skill_ids_json=excluded.loaded_skill_ids_json,skill_state_json=excluded.skill_state_json,
            updated_at=excluded.updated_at
        """.trimIndent(),
        listOf(text(sessionId)) + projection.fields() + text(time),
    )
}

private fun ChatSkillProjection.fields() = listOf(json(active), json(loaded), json(state))
private fun String?.parsed(): JsonValue? = this?.let { runCatching { JsonValue.parse(it) }.getOrNull() }
private fun SqlRow.nullableText(index: Int): String? = if (isNull(index)) null else text(index)
