package com.deepstudent.services.script.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.script.api.ScriptLimits

internal data class S321PtcHandle(val sha256: String, val size: Int) {
    private val id get() = "ptc-result:$sha256"

    fun json() = JsonValue.Object.Builder().put("id", id).put("sha256", sha256).put("size_bytes", size).build()

    fun matches(bytes: ByteArray): Boolean = bytes.size == size && Digests.sha256Hex(bytes) == sha256

    companion object {
        private val hashPattern = Regex("[0-9a-f]{64}")

        fun from(bytes: ByteArray) = S321PtcHandle(Digests.sha256Hex(bytes), bytes.size)

        fun parse(value: JsonValue.Object): S321PtcHandle? {
            val sha256 = (value["sha256"] as? JsonValue.Text)?.value ?: return null
            val size = (value["size_bytes"] as? JsonValue.Number)?.asLongOrNull() ?: return null
            if (!hashPattern.matches(sha256) || size !in 1L..ScriptLimits.DEFAULT_MAX_RESULT_BYTES.toLong()) return null
            return S321PtcHandle(sha256, size.toInt()).takeIf { it.json() == value }
        }
    }
}

internal object S321PtcResultPages {
    const val DEFAULT_LIMIT = 8 * 1024
    private const val MAX_LIMIT = 32 * 1024

    fun page(bytes: ByteArray, sha256: String, offset: Long, limit: Int): JsonValue.Object {
        val start = offset.coerceAtMost(bytes.size.toLong()).toInt()
        require(start == bytes.size || !continuation(bytes[start])) { "offset splits a UTF-8 character" }
        val end = pageEnd(bytes, start, limit.coerceAtMost(MAX_LIMIT))
        return JsonValue.Object.Builder()
            .put("content", bytes.decodeToString(start, end, throwOnInvalidSequence = true))
            .put("encoding", "utf-8")
            .put("offset", start)
            .put("next_offset", end)
            .put("total_size", bytes.size)
            .put("eof", end == bytes.size)
            .put("sha256", sha256)
            .build()
    }

    private fun pageEnd(bytes: ByteArray, start: Int, limit: Int): Int {
        var end = minOf(start + limit, bytes.size)
        while (end > start && end < bytes.size && continuation(bytes[end])) end--
        if (end != start || start == bytes.size) return end
        // A tiny positive limit still has to make forward progress over one complete character.
        end++
        while (end < bytes.size && continuation(bytes[end])) end++
        return end
    }

    private fun continuation(value: Byte): Boolean = value.toInt() and 0b1100_0000 == 0b1000_0000
}
