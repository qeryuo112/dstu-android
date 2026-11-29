package com.deepstudent.services.providers.api

import java.util.Base64
import java.util.Collections
import java.util.Locale

/**
 * Actual media format of a resolved attachment, sniffed from magic bytes.
 * Image prefixes mirror the frozen `sniffImageMime`; WAV/MP3/PDF extend the
 * same magic-byte idea for protocols that declare audio/documents explicitly.
 * Null ("unknown") never becomes a part.
 */
enum class SniffedMediaFormat(val mediaType: String) {
    JPEG("image/jpeg"),
    PNG("image/png"),
    GIF("image/gif"),
    WEBP("image/webp"),
    BMP("image/bmp"),
    WAV("audio/wav"),
    MP3("audio/mp3"),
    PDF("application/pdf"),
    ;

    companion object {
        fun sniff(bytes: ByteArray): SniffedMediaFormat? = MediaMagicTable.sniff(bytes)
    }
}

/**
 * Table-driven magic byte owner for the provider media contract. RIFF
 * containers are matched by their 4-byte kind at offset 8 (WEBP / WAVE).
 * The chat attachment candidate keeps a structurally identical table so the
 * modules stay independent; both mirror the frozen `sniffImageMime` prefixes.
 */
private object MediaMagicTable {
    private class Prefix(val prefix: IntArray, val format: SniffedMediaFormat)

    private val PREFIXES = listOf(
        Prefix(intArrayOf(0xff, 0xd8, 0xff), SniffedMediaFormat.JPEG),
        Prefix(intArrayOf(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a), SniffedMediaFormat.PNG),
        Prefix(intArrayOf(0x47, 0x49, 0x46, 0x38, 0x37, 0x61), SniffedMediaFormat.GIF),
        Prefix(intArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61), SniffedMediaFormat.GIF),
        Prefix(intArrayOf(0x42, 0x4d), SniffedMediaFormat.BMP),
        Prefix(intArrayOf(0x49, 0x44, 0x33), SniffedMediaFormat.MP3),
        Prefix(intArrayOf(0xff, 0xfb), SniffedMediaFormat.MP3),
        Prefix(intArrayOf(0xff, 0xf3), SniffedMediaFormat.MP3),
        Prefix(intArrayOf(0x25, 0x50, 0x44, 0x46), SniffedMediaFormat.PDF),
    )

    private val RIFF_KINDS = mapOf(
        0x57454250 to SniffedMediaFormat.WEBP, // "WEBP"
        0x57415645 to SniffedMediaFormat.WAV, // "WAVE"
    )

    fun sniff(bytes: ByteArray): SniffedMediaFormat? {
        PREFIXES.firstOrNull { rule -> matches(bytes, rule.prefix) }?.let { return it.format }
        val riff = riffKind(bytes) ?: return null
        return RIFF_KINDS[riff]
    }

    private fun matches(bytes: ByteArray, prefix: IntArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (index in prefix.indices) {
            if ((bytes[index].toInt() and 0xff) != prefix[index]) return false
        }
        return true
    }

    private fun riffKind(bytes: ByteArray): Int? {
        if (bytes.size < 12 || !matches(bytes, intArrayOf(0x52, 0x49, 0x46, 0x46))) return null
        val a = bytes[8].toInt() and 0xff
        val b = bytes[9].toInt() and 0xff
        val c = bytes[10].toInt() and 0xff
        val d = bytes[11].toInt() and 0xff
        return (a shl 24) or (b shl 16) or (c shl 8) or d
    }
}

/**
 * One resolved attachment ready to become a protocol-native request part.
 *
 * Bytes are owned by the holder; [base64] is the standard (padded) encoding
 * of the verified content. [durableId] keeps the resources-service identity.
 * [sha256]/[size] must describe exactly [bytes]; [base64] must decode to the
 * same content. The value is redacted in [toString] like every other provider
 * request value.
 */
class ProviderMediaPart(
    val sniffed: SniffedMediaFormat,
    bytes: ByteArray,
    val base64: String,
    val durableId: String,
    val sha256: String,
    val size: Long,
) {
    val bytes: ByteArray = bytes.copyOf()

    init {
        require(base64.isNotEmpty() && base64.length <= MAX_BASE64_CHARS) { "invalid media base64 payload" }
        require(durableId.matches(DURABLE_ID)) { "invalid media durable id" }
        require(SHA256.matches(sha256)) { "invalid media hash" }
        require(size >= 0 && size == bytes.size.toLong()) { "media size does not match bytes" }
        val decoded = runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
        require(decoded != null && decoded.contentEquals(bytes)) { "media base64 does not match bytes" }
    }

    val mediaType: String get() = sniffed.mediaType

    val kind: ProviderMediaKind get() = ProviderMediaKind.of(mediaType)

    override fun equals(other: Any?): Boolean =
        other is ProviderMediaPart && other.sniffed == sniffed && other.bytes.contentEquals(bytes) &&
            other.base64 == base64 && other.durableId == durableId &&
            other.sha256 == sha256 && other.size == size

    override fun hashCode(): Int = durableId.hashCode() * 31 + sha256.hashCode()

    override fun toString(): String = "ProviderMediaPart(mediaType=$mediaType, durableId=$durableId, sha256=${sha256.take(12)}, size=$size)"

    companion object {
        const val MAX_BASE64_CHARS = 160 * 1024 * 1024 / 3 * 4
        val SHA256 = Regex("[0-9a-f]{64}")
        val DURABLE_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}

/**
 * Media kind, aligned with the frozen desktop `infer_file_type`
 * (`types.rs VfsFile::infer_file_type`): image/audio/video by actual MIME
 * prefix, everything else is a document.
 */
enum class ProviderMediaKind(val wireName: String) {
    IMAGE("image"),
    AUDIO("audio"),
    VIDEO("video"),
    DOCUMENT("document"),
    ;

    companion object {
        fun of(mediaType: String): ProviderMediaKind {
            val normalized = mediaType.trim().lowercase(Locale.ROOT)
            return when {
                normalized.startsWith("image/") -> IMAGE
                normalized.startsWith("audio/") -> AUDIO
                normalized.startsWith("video/") -> VIDEO
                else -> DOCUMENT
            }
        }
    }
}

/**
 * A capability decision for one attachment on one resolved route. Selection
 * requires BOTH the model capability flags (images/audio from
 * [ModelCapabilities]) and the protocol's supported shapes; the declared
 * media type alone is never sufficient. Frozen desktop contract: unsupported
 * media is a fixed failure, never silently dropped or downgraded to text.
 */
sealed interface ProviderMediaDecision {
    /** Encode this attachment for the resolved protocol. */
    data class Supported(val part: ProviderMediaPart) : ProviderMediaDecision

    /** Fixed failure with a stable machine code; message carries no bytes or file names. */
    data class Unsupported(val code: ProviderMediaUnsupportedCode, val detail: String) : ProviderMediaDecision
}

enum class ProviderMediaUnsupportedCode(val wireName: String) {
    PROTOCOL_MEDIA_UNSUPPORTED("protocol_media_unsupported"),
    MEDIA_KIND_UNSUPPORTED("media_kind_unsupported"),
    MEDIA_FORMAT_UNSUPPORTED("media_format_unsupported"),
    MEDIA_BUDGET_EXCEEDED("media_budget_exceeded"),
    ;

    companion object {
        fun fromWire(value: String): ProviderMediaUnsupportedCode? = entries.firstOrNull { it.wireName == value }
    }
}

/**
 * Ordered media parts of one user turn. Order follows the frozen context
 * compiler: attachments stay in their request order and never interleave with
 * history images.
 */
class ProviderMediaTurn(
    parts: List<ProviderMediaPart>,
    uploadedFileIds: Map<String, String> = emptyMap(),
    val capabilities: ModelCapabilities = ModelCapabilities(),
    uploadedDocuments: List<String> = emptyList(),
) {
    val parts: List<ProviderMediaPart> = Collections.unmodifiableList(ArrayList(parts))
    val uploadedFileIds: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(uploadedFileIds))
    val uploadedDocuments: List<String> = Collections.unmodifiableList(ArrayList(uploadedDocuments))

    init {
        require(parts.size + uploadedDocuments.size <= MAX_PARTS) { "too many media parts in one turn" }
        require(uploadedDocuments.all { it.matches(Regex("file-api-[A-Za-z0-9_-]{1,250}")) }) { "invalid uploaded document id" }
    }

    override fun toString(): String = "ProviderMediaTurn(count=${parts.size})"

    companion object {
        /** DeepSeek official Responses allows at most 20 files per request. */
        const val MAX_PARTS = 20
    }
}

/**
 * Protocol-level media support matrix. Frozen desktop contracts:
 * - Responses: user images (`input_image`) and uploaded documents
 *   (`input_file`, user role only). No audio.
 * - Chat Completions: images (`image_url`) and `input_audio` (WAV/MP3 only).
 *   No documents, no video.
 * - Anthropic Messages: images only (`image` base64 blocks).
 * - Gemini GenerateContent: images and audio via `inlineData` (audio is the
 *   explicit extension of the frozen converter part shape). No documents.
 */
object ProviderMediaMatrix {
    val RESPONSES_IMAGES: Set<String> = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    val RESPONSES_DOCUMENTS: Set<String> = setOf("application/pdf")
    val CHAT_IMAGES: Set<String> = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    val CHAT_AUDIO: Map<String, String> = mapOf(
        "audio/wav" to "wav",
        "audio/x-wav" to "wav",
        "audio/wave" to "wav",
        "audio/mp3" to "mp3",
        "audio/mpeg" to "mp3",
    )
    val ANTHROPIC_IMAGES: Set<String> = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    val GEMINI_IMAGES: Set<String> = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    val GEMINI_AUDIO: Set<String> = setOf("audio/wav", "audio/x-wav", "audio/mp3", "audio/mpeg")

    fun chatAudioFormat(mediaType: String): String? = CHAT_AUDIO[mediaType.trim().lowercase(Locale.ROOT)]
}
