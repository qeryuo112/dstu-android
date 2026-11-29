package com.deepstudent.features.chat.backend.context

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatMessage

/**
 * Desktop attachment views over the snapshot payload (history-loader.ts
 * images/documents steps): legacy image base64 list and document attachments.
 * Text documents decode inline; non-text payloads keep base64 only.
 */
internal object AttachmentViews {

    private val TEXT_DOCUMENT_MIMES = setOf(
        "application/json",
        "application/xml",
        "application/javascript",
    )

    fun images(message: ChatMessage): List<MultimodalContentPart.ImageUrl> {
        val attachments = message.payload.attachments as? JsonValue.Array ?: return emptyList()
        return attachments.values.mapNotNull(::image)
    }

    fun documents(message: ChatMessage): List<DocAttachment>? {
        val attachments = message.payload.attachments as? JsonValue.Array ?: return null
        val docs = mutableListOf<DocAttachment>()
        for (entry in attachments.values) {
            val doc = document(entry) ?: continue
            docs.add(doc)
        }
        return docs.ifEmpty { null }
    }

    private fun image(entry: JsonValue): MultimodalContentPart.ImageUrl? {
        val obj = entry as? JsonValue.Object ?: return null
        if (text(obj, "type") != "image") return null
        val preview = text(obj, "previewUrl") ?: return null
        val base64 = dataPayload(obj) ?: return null
        val mime = preview.substringBefore(',').removePrefix("data:").removeSuffix(";base64")
        if (!mime.startsWith("image/")) return null
        return MultimodalContentPart.ImageUrl(mime, base64)
    }

    private fun document(entry: JsonValue): DocAttachment? {
        val obj = entry as? JsonValue.Object ?: return null
        if (text(obj, "type") != "document") return null
        val mime = text(obj, "mimeType").orEmpty()
        val base64 = dataPayload(obj)
        val isText = mime.startsWith("text/") || mime in TEXT_DOCUMENT_MIMES
        return DocAttachment(
            name = text(obj, "name").orEmpty(),
            mimeType = mime,
            sizeBytes = (obj["size"] as? JsonValue.Number)?.asLongOrNull() ?: 0L,
            textContent = if (isText) decodedText(base64) else null,
            base64Content = if (isText) null else base64,
        )
    }

    private fun dataPayload(obj: JsonValue.Object): String? {
        val preview = text(obj, "previewUrl") ?: return null
        if (!preview.startsWith("data:")) return null
        return preview.substringAfter(",", "").ifEmpty { null }
    }

    private fun decodedText(base64: String?): String? {
        base64 ?: return null
        return runCatching {
            String(java.util.Base64.getDecoder().decode(base64), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun text(obj: JsonValue.Object, key: String): String? = (obj[key] as? JsonValue.Text)?.value
}
