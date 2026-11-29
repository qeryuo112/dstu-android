package com.deepstudent.features.chat.api

import com.deepstudent.core.common.json.JsonValue

/** Verified and materialized attachment, before the repository links it to a message. */
data class ChatAttachmentRecord(
    val id: String,
    val source: DraftAttachmentReference,
    val kind: String,
    val mediaType: String,
    val size: Long,
    val storagePath: String,
) {
    init {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "invalid chat attachment id" }
        require(storagePath == "active/chat_attachments/$id/${source.sha256}" && size >= 0) { "invalid chat attachment storage" }
        require(kind in setOf("image", "document", "audio", "video", "other") && mediaType.isNotBlank()) { "invalid chat attachment type" }
    }

    fun messageReference(): JsonValue.Object = JsonValue.Object.Builder()
        .put("id", id).put("name", source.name).put("type", kind).put("mimeType", mediaType).put("size", size)
        .put("status", "ready").put("storagePath", storagePath).put("resourceId", source.resourceId.value).build()

    override fun toString(): String = "ChatAttachmentRecord(kind=$kind,size=$size)"
}
