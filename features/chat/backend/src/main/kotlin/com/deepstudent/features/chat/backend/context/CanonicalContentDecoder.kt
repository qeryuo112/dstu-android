package com.deepstudent.features.chat.backend.context

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatMessage

/**
 * Metadata `canonicalContent` decode (images.ts parseCanonicalContent). Any
 * malformed entry rejects the whole array, mirroring
 * `serde_json::from_value(...).ok()`. Optional string fields accept
 * absent/null/text; anything else invalidates the decode.
 */
internal object CanonicalContentDecoder {

    fun decode(value: JsonValue): List<CanonicalContentPart>? {
        val array = value as? JsonValue.Array ?: return null
        val parts = mutableListOf<CanonicalContentPart>()
        for (entry in array.values) {
            val obj = entry as? JsonValue.Object ?: return null
            parts.add(decodeEntry(obj) ?: return null)
        }
        return parts
    }

    /** canonicalContentForHistory: active-variant artifacts replace derived refs. */
    fun metadataOf(message: ChatMessage): MessageMetadata? {
        val metadata = message.payload.metadata as? JsonValue.Object
        val canonical = metadata?.get("canonicalContent")?.let { decode(it) }
        val activeArtifacts = activeVariantArtifacts(message)
        val effective = when {
            activeArtifacts != null -> {
                if (activeArtifacts.isEmpty()) return null
                canonical.orEmpty().filterNot { it is CanonicalContentPart.DerivedArtifactRef } + activeArtifacts
            }

            else -> canonical
        }
        if (effective.isNullOrEmpty()) return null
        return MessageMetadata(canonicalContent = effective)
    }

    private fun activeVariantArtifacts(message: ChatMessage): List<CanonicalContentPart>? {
        val active = message.variantItems()?.firstOrNull { it.id == message.links.activeVariantId }
        val meta = active?.metadata as? JsonValue.Object ?: return null
        val artifacts = meta["canonicalArtifacts"]?.let { decode(it) } ?: return null
        return artifacts
    }

    private fun decodeEntry(obj: JsonValue.Object): CanonicalContentPart? = when (
        (obj["type"] as? JsonValue.Text)?.value
    ) {
        "text" -> decodeText(obj)
        "image_ref" -> decodeImageRef(obj)
        "file_ref" -> decodeFileRef(obj)
        "citation_ref" -> decodeCitationRef(obj)
        "derived_artifact_ref" -> decodeDerivedArtifact(obj)
        else -> null
    }

    private fun textOrNull(obj: JsonValue.Object, key: String): String? = (obj[key] as? JsonValue.Text)?.value

    /** Optional string fields: absent/null/text pass, others reject the decode. */
    private fun optionalStringsValid(obj: JsonValue.Object, keys: List<String>): Boolean = keys.all { key ->
        when (obj[key]) {
            null, is JsonValue.Null, is JsonValue.Text -> true
            else -> false
        }
    }

    private fun boolField(obj: JsonValue.Object, key: String, fallback: Boolean): Boolean? = when (val value = obj[key]) {
        null, is JsonValue.Null -> fallback
        is JsonValue.Bool -> value.value
        else -> null
    }

    private fun decodeText(obj: JsonValue.Object): CanonicalContentPart.Text? {
        val text = textOrNull(obj, "text") ?: return null
        return CanonicalContentPart.Text(text)
    }

    private fun decodeImageRef(obj: JsonValue.Object): CanonicalContentPart.ImageRef? {
        val imageId = textOrNull(obj, "image_id") ?: return null
        val mime = textOrNull(obj, "mime_type") ?: return null
        val pinned = boolField(obj, "pinned", false) ?: return null
        val hit = boolField(obj, "retrieval_hit", false) ?: return null
        if (!optionalStringsValid(obj, CANONICAL_OPTIONAL_STRINGS)) return null
        return CanonicalContentPart.ImageRef(imageId, mime, pinned, hit)
    }

    private fun decodeFileRef(obj: JsonValue.Object): CanonicalContentPart.FileRef? {
        val fileId = textOrNull(obj, "file_id") ?: return null
        val mime = textOrNull(obj, "mime_type") ?: return null
        if (!optionalStringsValid(obj, FILE_OPTIONAL_STRINGS)) return null
        return CanonicalContentPart.FileRef(fileId, mime)
    }

    private fun decodeCitationRef(obj: JsonValue.Object): CanonicalContentPart.CitationRef? {
        val citationId = textOrNull(obj, "citation_id") ?: return null
        if (!optionalStringsValid(obj, listOf("resource_id", "label"))) return null
        return CanonicalContentPart.CitationRef(citationId)
    }

    private fun decodeDerivedArtifact(obj: JsonValue.Object): CanonicalContentPart.DerivedArtifactRef? {
        val artifactId = textOrNull(obj, "artifact_id") ?: return null
        val artifactType = textOrNull(obj, "artifact_type") ?: return null
        val content = textOrNull(obj, "content") ?: return null
        val createdAt = createdAtOf(obj) ?: return null
        val sourceIds = sourceImageIds(obj) ?: return null
        if (!optionalStringsValid(obj, listOf("producer_model_id"))) return null
        return CanonicalContentPart.DerivedArtifactRef(artifactId, artifactType, content, sourceIds, createdAt)
    }

    private fun createdAtOf(obj: JsonValue.Object): Long? = (obj["created_at"] as? JsonValue.Number)
        ?.takeIf { it.isIntegerLiteral() }?.asLongOrNull()

    private fun sourceImageIds(obj: JsonValue.Object): List<String>? {
        val array = obj["source_image_ids"] as? JsonValue.Array ?: return null
        return array.values.map { (it as? JsonValue.Text)?.value ?: return null }
    }

    private val CANONICAL_OPTIONAL_STRINGS =
        listOf("name", "resource_id", "source_id", "blob_hash", "content_hash")
    private val FILE_OPTIONAL_STRINGS = listOf(
        "name",
        "resource_id",
        "blob_hash",
        "content_hash",
        "deepseek_file_id",
        "deepseek_config_id",
    )
}
