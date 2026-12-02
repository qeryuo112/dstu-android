package com.deepstudent.features.skills.backend

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonParser
import com.deepstudent.core.common.json.JsonValue

private val fieldName = Regex("[A-Za-z0-9_.-]{1,128}")

/** Reads one block field or a same-line flow collection. Quotes and separators share one scanner. */
internal class HeaderCursor(private val input: String) {
    private var next = 0

    fun key(): String {
        spaces()
        val name = when (peek()) {
            '\'', '"' -> quoted()
            else -> bareKey()
        }
        if (!fieldName.matches(name)) invalidManifest()
        expect(':')
        return name
    }

    fun atEnd(): Boolean {
        spaces()
        return peek() == null || commentStarts()
    }

    fun lineValue(depth: Int): HeaderValue = value(depth, flow = false).also { requireEnd() }

    fun lineItem(): String = scalar(flow = false).also { requireEnd() }

    private fun value(depth: Int, flow: Boolean): HeaderValue {
        headerDepth(depth)
        spaces()
        return when (peek()) {
            '{' -> map(depth)
            '[' -> items()
            else -> HeaderValue.Scalar(scalar(flow))
        }
    }

    private fun map(depth: Int): HeaderValue.Mapping {
        expect('{')
        val fields = linkedMapOf<String, HeaderValue>()
        while (!take('}')) {
            val name = key()
            fields.putField(name, value(depth + 1, flow = true))
            if (take('}')) break
            expect(',')
        }
        return HeaderValue.Mapping(fields)
    }

    private fun items(): HeaderValue.Items {
        expect('[')
        val values = mutableListOf<String>()
        while (!take(']')) {
            values += scalar(flow = true)
            if (take(']')) break
            expect(',')
        }
        return HeaderValue.Items(values)
    }

    private fun scalar(flow: Boolean): String {
        spaces()
        val text = when (peek()) {
            '\'', '"' -> quoted()
            else -> plain(flow)
        }
        if (text.any(Char::isISOControl) || !Charsets.UTF_8.newEncoder().canEncode(text)) invalidManifest()
        return text
    }

    private fun bareKey(): String {
        val start = next
        while (peek()?.let { it.isLetterOrDigit() || it in "_.-" } == true) next++
        return input.substring(start, next)
    }

    private fun plain(flow: Boolean): String {
        val first = peek() ?: invalidManifest()
        if (first in "!&*|>%@`[{]}?," || commentStarts()) invalidManifest()
        val start = next
        while (!endsPlain(flow)) next++
        val text = input.substring(start, next).trimEnd(' ', '\t')
        if (text.isEmpty() || ": " in text || ":\t" in text || text.endsWith(':')) invalidManifest()
        return text
    }

    private fun endsPlain(flow: Boolean): Boolean {
        val ch = peek() ?: return true
        if (commentStarts()) return true
        if (flow && ch in "[{") invalidManifest()
        return flow && ch in ",]}"
    }

    private fun quoted(): String = if (peek() == '\'') singleQuoted() else doubleQuoted()

    private fun singleQuoted(): String {
        next++
        val result = StringBuilder()
        while (true) {
            val ch = peek() ?: invalidManifest()
            next++
            if (ch == '\'') {
                if (peek() != '\'') return result.toString()
                next++
            }
            result.append(ch)
        }
    }

    private fun doubleQuoted(): String {
        val start = next++
        while (true) {
            val ch = peek() ?: invalidManifest()
            next++
            when (ch) {
                '"' -> return decodeString(input.substring(start, next))
                '\\' -> next++
            }
        }
    }

    private fun decodeString(raw: String): String = try {
        (JsonParser.parse(raw) as? JsonValue.Text)?.value ?: invalidManifest()
    } catch (_: DstuException) {
        invalidManifest()
    }

    private fun requireEnd() {
        if (!atEnd()) invalidManifest()
    }

    private fun expect(ch: Char) {
        if (!take(ch)) invalidManifest()
    }

    private fun take(ch: Char): Boolean {
        spaces()
        if (peek() != ch) return false
        next++
        return true
    }

    private fun commentStarts(): Boolean = peek() == '#' && (next == 0 || input[next - 1] in " \t")

    private fun spaces() {
        while (peek()?.let { it in " \t" } == true) next++
    }

    private fun peek(): Char? = input.getOrNull(next)
}
