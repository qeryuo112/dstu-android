package com.deepstudent.features.chat.data

import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SqlChatHistoryAttachment(
    val id: String,
    val owner: SqlChatHistoryAttachmentOwner,
    val metadata: SqlChatHistoryAttachmentMetadata,
    val asset: SqlChatHistoryAttachmentAsset,
) {
    val sessionId: String get() = owner.sessionId
    val messageId: String get() = owner.messageId
    val messageRole: String get() = owner.role
    val messageDeletedAt: String? get() = owner.deletedAt
    val name: String get() = metadata.name
    val type: String get() = metadata.type
    val mimeType: String get() = metadata.mimeType
    val size: Long get() = asset.size
    val status: String get() = asset.status
    val previewUrl: String? get() = asset.previewUrl
    val storagePath: String? get() = asset.storagePath
    val contentHash: String? get() = asset.contentHash
    val deletedAt: String? get() = asset.deletedAt
}

data class SqlChatHistoryAttachmentOwner(val sessionId: String, val messageId: String, val role: String, val deletedAt: String?)

data class SqlChatHistoryAttachmentMetadata(val name: String, val type: String, val mimeType: String)

data class SqlChatHistoryAttachmentAsset(
    val size: Long,
    val status: String,
    val previewUrl: String?,
    val storagePath: String?,
    val contentHash: String?,
    val deletedAt: String?,
)

data class SqlChatHistoryAttachmentLookup(val row: SqlChatHistoryAttachment?, val idExists: Boolean)

class SqlChatHistoryAttachments(private val database: () -> SqlDatabase) {
    suspend fun lookup(sessionId: String, messageId: String, attachmentId: String): SqlChatHistoryAttachmentLookup =
        withContext(Dispatchers.IO) {
            database().readSnapshot {
                val row = query(OWNED_SQL, listOf(text(attachmentId), text(messageId), text(sessionId)), ::attachmentRow).singleOrNull()
                val exists = row != null ||
                    query("SELECT 1 FROM chat_v2_attachments WHERE id=?", listOf(text(attachmentId))) { true }.isNotEmpty()
                SqlChatHistoryAttachmentLookup(row, exists)
            }
        }

    private companion object {
        val OWNED_SQL = """SELECT a.id,m.session_id,a.message_id,m.role,m.deleted_at,a.name,a.type,a.mime_type,a.size,a.status,
            a.preview_url,a.storage_path,a.content_hash,a.deleted_at FROM chat_v2_attachments a
            JOIN chat_v2_messages m ON m.id=a.message_id
            WHERE a.id=? AND a.message_id=? AND m.session_id=?
        """.trimIndent()
    }
}

private fun attachmentRow(row: SqlRow) = SqlChatHistoryAttachment(
    id = row.text(0),
    owner = SqlChatHistoryAttachmentOwner(row.text(1), row.text(2), row.text(3), row.optionalText(4)),
    metadata = SqlChatHistoryAttachmentMetadata(row.text(5), row.text(6), row.text(7)),
    asset = SqlChatHistoryAttachmentAsset(
        row.long(8),
        row.text(9),
        row.optionalText(10),
        row.optionalText(11),
        row.optionalText(12),
        row.optionalText(13),
    ),
)

private fun SqlRow.optionalText(index: Int): String? = if (isNull(index)) null else text(index)
