package com.deepstudent.features.chat.backend.application.tools

/**
 * Durable owner of one tool result payload. The artifact is stored before any reference reaches the
 * loop; a caller that is cancelled mid-store sees the exception and never a reference.
 */
fun interface ToolArtifactSink {
    suspend fun store(bytes: ByteArray): ToolArtifactRef
}

/** Identity of one saved artifact. [sha256] is the hex digest of the exact stored bytes. */
data class ToolArtifactRef(val attachmentId: String, val resourceId: String, val sha256: String, val bytes: Long)

/**
 * Longest prefix of [text] whose UTF-8 encoding fits [maxUtf8Bytes], cut only between code points,
 * so a multi-byte character or surrogate pair is never split and the result is always valid UTF-8.
 */
fun toolResultPreview(text: String, maxUtf8Bytes: Int = 2048): String {
    require(maxUtf8Bytes >= 0) { "invalid preview byte limit" }
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        val width = utf8Width(codePoint)
        if (bytes + width > maxUtf8Bytes) break
        bytes += width
        index += Character.charCount(codePoint)
    }
    return text.substring(0, index)
}

private fun utf8Width(codePoint: Int): Int = when {
    codePoint <= 0x7F -> 1
    codePoint <= 0x7FF -> 2
    codePoint <= 0xFFFF -> 3
    else -> 4
}
