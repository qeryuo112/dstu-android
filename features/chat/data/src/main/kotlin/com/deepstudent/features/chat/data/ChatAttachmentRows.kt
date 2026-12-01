package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentRecord
import com.deepstudent.platform.database.SqlOperations

internal fun SqlOperations.putPreparedChatAttachments(messageId: String, records: List<ChatAttachmentRecord>, at: String) {
    if (records.isEmpty()) return
    val message = listOf(text(messageId))
    val original = query("SELECT attachments_json FROM chat_v2_messages WHERE id=?", message) { row ->
        if (row.isNull(0)) null else JsonValue.parse(row.text(0)) as? JsonValue.Array
    }.single()
    val ids = records.mapTo(hashSetOf()) { it.id }
    val untouched = original?.values.orEmpty().filterNot {
        (it as? JsonValue.Object)?.get("id")?.let { id -> (id as? JsonValue.Text)?.value } in
            ids
    }
    records.forEach { putAttachmentRow(messageId, it, at) }
    execute(
        "UPDATE chat_v2_messages SET attachments_json=? WHERE id=? AND attachments_json IS NOT ?",
        json(JsonValue.array(untouched + records.map(ChatAttachmentRecord::messageReference))).let { listOf(it, text(messageId), it) },
    )
}

internal fun SqlOperations.applyGenerationAttachments(
    plan: com.deepstudent.features.chat.backend.application.ChatGenerationPlan,
    records: List<ChatAttachmentRecord>,
) {
    val user = plan.user.id
    if (plan.request.intent is com.deepstudent.features.chat.api.ChatGenerationIntent.Edit && plan.request.attachments != null) {
        val retained = records.mapTo(hashSetOf()) { it.id }
        val existing = query("SELECT id FROM chat_v2_attachments WHERE message_id=?", listOf(text(user))) { it.text(0) }
        for (id in existing.filterNot(retained::contains)) {
            execute("DELETE FROM chat_v2_attachments WHERE id=? AND message_id=?", listOf(text(id), text(user)))
        }
        execute("UPDATE chat_v2_messages SET attachments_json=NULL WHERE id=? AND attachments_json IS NOT NULL", listOf(text(user)))
    }
    putPreparedChatAttachments(user, records, plan.attempt.startedAt.toString())
}

private fun SqlOperations.putAttachmentRow(messageId: String, record: ChatAttachmentRecord, at: String) {
    val existing = query("SELECT message_id,storage_path FROM chat_v2_attachments WHERE id=?", listOf(text(record.id))) {
        it.text(0) to it.text(1)
    }.singleOrNull()
    if (existing != null) {
        check(existing == (messageId to record.storagePath)) { "chat attachment belongs to a different message" }
        return
    }
    execute(
        """INSERT INTO chat_v2_attachments(id,message_id,name,type,mime_type,size,status,storage_path,content_hash,created_at,updated_at)
            VALUES(?,?,?,?,?,?,'ready',?,?,?,?)""",
        listOf(
            text(record.id), text(messageId), text(record.source.name), text(record.kind), text(record.mediaType),
            integer(record.size), text(record.storagePath), text(record.source.sha256), text(at), text(at),
        ),
    )
}
