package com.deepstudent.app.runtime

import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.chat.api.MemoryFlushSegment
import java.nio.ByteBuffer
import java.security.MessageDigest

internal object MainCompactionFlushSegments {
    fun freeze(sessionId: String, previous: String?, range: MainCompactionRange): List<MemoryFlushSegment> =
        split(range.text.trim()).mapIndexed { ordinal, text ->
            MemoryFlushSegment(segmentId(sessionId, previous, range, ordinal), ordinal, text)
        }

    private fun split(text: String): List<String> = buildList {
        var current = StringBuilder()
        var currentSize = 0
        var start = 0
        while (start < text.length) {
            val next = text.indexOf("\n\n", start)
            val end = if (next < 0) text.length else next + 2
            val size = text.codePointCount(start, end)
            if (currentSize > 0 && currentSize + size > SEGMENT_LIMIT) {
                add(current.toString())
                current = StringBuilder()
                currentSize = 0
            }
            // Flush complete pieces of oversized units; a final partial piece can share the next unit.
            var remaining = size
            while (remaining > SEGMENT_LIMIT) {
                val cut = text.offsetByCodePoints(start, SEGMENT_LIMIT)
                add(text.substring(start, cut))
                start = cut
                remaining -= SEGMENT_LIMIT
            }
            current.append(text, start, end)
            currentSize += remaining
            start = end
        }
        if (currentSize > 0) add(current.toString())
    }

    private fun segmentId(sessionId: String, previous: String?, range: MainCompactionRange, ordinal: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val parts = listOf("compaction-memory-flush-v1", sessionId, previous.orEmpty(), range.start, range.endExclusive, ordinal.toString())
        for (part in parts) {
            val bytes = part.encodeToByteArray()
            digest.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(bytes.size.toLong()).array())
            digest.update(bytes)
        }
        return "seg_${Digests.toHex(digest.digest()).take(32)}"
    }

    private const val SEGMENT_LIMIT = 12_000
}
