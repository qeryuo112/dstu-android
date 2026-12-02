package com.deepstudent.services.script.data

import com.deepstudent.core.common.json.JsonValue

internal object S321PtcResultJson {
    data class Printed(val text: String, val bytes: ByteArray)

    fun print(value: JsonValue, maxBytes: Int): Printed? {
        val text = try {
            Writer(maxBytes).apply { append(value, 0) }.output.toString()
        } catch (_: TooLarge) {
            return null
        }
        val bytes = text.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= maxBytes) Printed(text, bytes) else null
    }

    private class TooLarge : RuntimeException()

    // Reuse the common scalar escaping and number literals. The engine already supplied member order.
    private class Writer(private val limit: Int) {
        val output = StringBuilder()

        fun append(value: JsonValue, depth: Int) {
            when (value) {
                is JsonValue.Array -> array(value, depth)
                is JsonValue.Object -> `object`(value, depth)
                else -> write(value.literal())
            }
        }

        private fun array(value: JsonValue.Array, depth: Int) {
            write("[")
            value.values.forEachIndexed { index, child ->
                line(index, depth + 1)
                append(child, depth + 1)
            }
            if (value.values.isNotEmpty()) line(0, depth)
            write("]")
        }

        private fun `object`(value: JsonValue.Object, depth: Int) {
            write("{")
            value.asMap().entries.forEachIndexed { index, (key, child) ->
                line(index, depth + 1)
                write(JsonValue.text(key).literal())
                write(": ")
                append(child, depth + 1)
            }
            if (!value.isEmpty()) line(0, depth)
            write("}")
        }

        private fun line(index: Int, depth: Int) {
            if (index > 0) write(",")
            write("\n")
            val padding = depth * 2
            reserve(padding)
            repeat(padding) { output.append(' ') }
        }

        private fun write(part: String) {
            reserve(part.length)
            output.append(part)
        }

        // The UTF-16 code unit length never exceeds the UTF-8 byte length of well-formed JSON.
        private fun reserve(count: Int) {
            if (count > limit - output.length) throw TooLarge()
        }
    }
}
