package com.deepstudent.features.chat.backend.context

import com.deepstudent.core.common.json.JsonValue

/**
 * S3.12 legacy request message shape, mirroring the frozen desktop
 * `LegacyChatMessage` (host/plugins/chat-pipeline/src/microcompact.ts) and the
 * Rust `dstu-core/src/models.rs::ChatMessage` field names it replays. Only the
 * fields the context compiler reads or rewrites are declared. Payload groups
 * are separate data classes so no constructor grows beyond the complexity gate.
 * Every toString stays redacted: lengths and counts, never content or bytes.
 */
data class LegacyChatMessage(
    val role: String,
    val content: String,
    /** Caller/timestamp/thinking group (desktop message header fields). */
    val header: MessageHeader = MessageHeader(),
    /** Image/document payload group (desktop attachment fields). */
    val attachments: MessageAttachments = MessageAttachments(),
    val toolCall: LegacyToolCall? = null,
    val toolResult: LegacyToolResult? = null,
    val metadata: MessageMetadata? = null,
) {
    override fun toString(): String = "LegacyChatMessage(role=$role, contentLength=${content.length}, " +
        "hasToolCall=${toolCall != null}, hasToolResult=${toolResult != null}, " +
        "imageCount=${attachments.imageBase64?.size ?: 0}, " +
        "multimodalParts=${attachments.multimodalContent?.size ?: 0})"
}

/** Desktop header group: timestamp, thinking, stable id. */
data class MessageHeader(
    val timestamp: String? = null,
    val thinkingContent: String? = null,
    val thoughtSignature: String? = null,
    val persistentStableId: String? = null,
    val sourceMessageId: String? = null,
)

/** Desktop attachment group: legacy images, documents, multimodal parts. */
data class MessageAttachments(
    val imageBase64: List<String>? = null,
    val docAttachments: List<DocAttachment>? = null,
    val multimodalContent: List<MultimodalContentPart>? = null,
) {
    override fun toString(): String = "MessageAttachments(images=${imageBase64?.size ?: 0}, " +
        "docs=${docAttachments?.size ?: 0}, parts=${multimodalContent?.size ?: 0})"
}

data class DocAttachment(
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val textContent: String?,
    val base64Content: String?,
) {
    override fun toString(): String = "DocAttachment(name=$name, mimeType=$mimeType, sizeBytes=$sizeBytes, " +
        "hasText=${textContent != null}, hasBytes=${base64Content != null})"
}

/** Serialization tag mirrors models.rs:108 (`serde(tag = "type", lowercase)`). */
sealed interface MultimodalContentPart {
    data class Text(val text: String) : MultimodalContentPart {
        override fun toString(): String = "Text(length=${text.length})"
    }

    /** `image_url` is the tag value; mediaType/base64 are the wire payload fields. */
    data class ImageUrl(val mediaType: String, val base64: String) : MultimodalContentPart {
        override fun toString(): String = "ImageUrl(mediaType=$mediaType, base64Length=${base64.length})"
    }
}

data class LegacyToolCall(val id: String, val toolName: String, val argsJson: JsonValue) {
    override fun toString(): String = "LegacyToolCall(id=$id, toolName=$toolName)"
}

data class LegacyToolResult(val callId: String, val ok: Boolean, val error: String? = null, val dataJson: JsonValue = JsonValue.Null) {
    override fun toString(): String = "LegacyToolResult(callId=$callId, ok=$ok, hasError=${error != null})"
}

/** Kind/hidden projection of the desktop `metadata` record. */
data class MessageMetadata(
    val kind: String? = null,
    val hidden: Boolean = false,
    val canonicalContent: List<CanonicalContentPart>? = null,
    val workspaceInjection: Boolean = false,
    val extra: Map<String, String> = emptyMap(),
)

/**
 * Canonical content parts (contracts/ipc L04 `CanonicalContentPart`): only the
 * members the compiler consumes. Malformed persisted arrays are rejected
 * wholesale by the decoder, matching `serde_json::from_value(...).ok()`.
 */
sealed interface CanonicalContentPart {
    data class Text(val text: String) : CanonicalContentPart {
        override fun toString(): String = "Text(length=${text.length})"
    }

    data class ImageRef(val imageId: String, val mimeType: String, val pinned: Boolean = false, val retrievalHit: Boolean = false) :
        CanonicalContentPart

    data class FileRef(val fileId: String, val mimeType: String) : CanonicalContentPart

    data class CitationRef(val citationId: String) : CanonicalContentPart

    data class DerivedArtifactRef(
        val artifactId: String,
        val artifactType: String,
        val content: String,
        val sourceImageIds: List<String>,
        val createdAt: Long,
    ) : CanonicalContentPart {
        override fun toString(): String = "DerivedArtifactRef(artifactId=$artifactId, artifactType=$artifactType, " +
            "contentLength=${content.length}, sources=${sourceImageIds.size})"
    }
}

/** helpers.rs::make_empty_message — role/content only. */
fun makeEmptyMessage(role: String, content: String): LegacyChatMessage = LegacyChatMessage(role = role, content = content)

/** microcompact.ts textPart/imagePart constructors. */
fun textPart(text: String): MultimodalContentPart = MultimodalContentPart.Text(text)

fun imagePart(mediaType: String, base64: String): MultimodalContentPart = MultimodalContentPart.ImageUrl(mediaType, base64)
