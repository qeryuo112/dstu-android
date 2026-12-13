package com.deepstudent.app.sync

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.resources.api.ChatAttachmentPath
import com.deepstudent.services.sync.api.SyncError
import com.deepstudent.services.sync.backend.SyncFailure
import com.deepstudent.services.sync.backend.SyncObjectLimits
import java.time.Instant

internal data class ChatAssetReference(val path: ChatAttachmentPath, val size: Long, val updatedAt: String)

internal fun chatAssetTimestampAfter(candidate: String, reference: String): Boolean {
    if (candidate.isBlank() || reference.isBlank()) return false
    val first = parseChatAssetTime(candidate)
    val second = parseChatAssetTime(reference)
    return if (first != null && second != null) first > second else candidate > reference
}

private fun parseChatAssetTime(value: String): Instant? = try {
    Instant.parse(value)
} catch (_: Exception) {
    value.toLongOrNull()?.let(Instant::ofEpochMilli)
}

internal object ChatAssetRows {
    fun from(changes: List<JsonValue.Object>): List<ChatAssetReference> {
        val finalRows = linkedMapOf<String, Pair<JsonValue.Object, JsonValue.Object>?>()
        changes.filter(::isAttachmentChange).forEach { change ->
            validateDatabase(change)
            val id = text(change, "record_id")
            if (id.isBlank()) invalid()
            finalRows[id] = if (text(change, "operation") == "Delete") {
                null
            } else {
                changeData(change)?.let { change to it }
            }
        }
        return finalRows.values.mapNotNull { candidate -> candidate?.let { resolve(it.first, it.second) } }
    }

    private fun isAttachmentChange(change: JsonValue.Object): Boolean =
        (change["table_name"] as? JsonValue.Text)?.value == "chat_v2_attachments"

    private fun validateDatabase(change: JsonValue.Object) {
        val value = change["database_name"] ?: return
        if (value != JsonValue.Null && (value as? JsonValue.Text)?.value != "chat_v2") invalid()
    }

    private fun changeData(change: JsonValue.Object): JsonValue.Object? = when (val data = change["data"]) {
        null, JsonValue.Null -> null
        is JsonValue.Object -> data
        else -> invalid()
    }

    private fun resolve(change: JsonValue.Object, row: JsonValue.Object): ChatAssetReference? {
        val id = text(change, "record_id")
        validateIdentity(row, id)
        if (text(row, "status") != "ready" || nullableText(row, "deleted_at") != null) return null
        return rowAsset(change, row, id)
    }

    private fun validateIdentity(row: JsonValue.Object, id: String) {
        if (text(row, "id") != id || text(row, "message_id").isBlank()) invalid()
    }

    private fun rowAsset(change: JsonValue.Object, row: JsonValue.Object, id: String): ChatAssetReference? {
        val pathText = nullableText(row, "storage_path") ?: return null
        val hash = nullableText(row, "content_hash") ?: invalid()
        val path = parsePath(pathText)
        if (path.attachmentId.value != id || path.sha256 != hash) invalid()
        val size = integer(row, "size")
        if (size < 0 || size > SyncObjectLimits.PAYLOAD_BYTES) throw SyncFailure(SyncError.LIMIT_EXCEEDED)
        return ChatAssetReference(path, size, nullableText(row, "updated_at") ?: text(change, "changed_at"))
    }

    private fun parsePath(value: String): ChatAttachmentPath = try {
        ChatAttachmentPath.parse(value)
    } catch (_: Exception) {
        invalid()
    }

    private fun text(value: JsonValue.Object, key: String): String = try {
        JsonFields.string(value, key)
    } catch (_: Exception) {
        invalid()
    }

    private fun nullableText(value: JsonValue.Object, key: String): String? = try {
        JsonFields.optionalString(value, key)
    } catch (_: Exception) {
        invalid()
    }

    private fun integer(value: JsonValue.Object, key: String): Long = try {
        JsonFields.integer(value, key)
    } catch (_: Exception) {
        invalid()
    }

    private fun invalid(): Nothing = throw SyncFailure(SyncError.INVALID_REPOSITORY)
}
