package com.deepstudent.features.skills.backend

internal sealed interface HeaderValue {
    class Scalar(val text: String) : HeaderValue
    class Items(val values: List<String>) : HeaderValue
    class Mapping(val fields: HeaderMapping) : HeaderValue
}

internal typealias HeaderMapping = Map<String, HeaderValue>

internal fun HeaderMapping.scalar(key: String): String? = when (val value = this[key]) {
    null -> null
    is HeaderValue.Scalar -> value.text
    else -> invalidManifest()
}

internal fun HeaderMapping.mapping(key: String): HeaderMapping? = when (val value = this[key]) {
    null -> null
    is HeaderValue.Mapping -> value.fields
    else -> invalidManifest()
}

internal fun MutableMap<String, HeaderValue>.putField(key: String, value: HeaderValue) {
    if (putIfAbsent(key, value) != null) invalidManifest()
}

internal fun headerDepth(depth: Int) {
    if (depth > 8) invalidManifest()
}

/** Only mappings, scalar strings and lists of strings; no YAML tags, anchors, or aliases. */
internal object SkillHeaderSyntax {
    fun parse(header: String): HeaderMapping {
        val lines = header.splitToSequence('\n').mapNotNull(::parseLine).toList()
        if (lines.isEmpty() || lines.first().indent != 0) invalidManifest()
        return BlockHeader(lines).parse()
    }

    private fun parseLine(raw: String): HeaderLine? {
        checkSkillCancellation()
        val line = raw.removeSuffix("\r")
        val content = line.trimStart(' ')
        if (content.isEmpty() || content.startsWith('#')) return null
        if (line.any { it.isISOControl() && it != '\t' } || content.startsWith('\t')) invalidManifest()
        return HeaderLine(line.length - content.length, content)
    }
}

private data class HeaderLine(val indent: Int, val content: String) {
    val isItem: Boolean get() = content == "-" || content.startsWith("- ")
}

private class BlockHeader(private val lines: List<HeaderLine>) {
    private var next = 0

    fun parse(): HeaderMapping {
        val root = mapping(0, 0)
        if (next != lines.size) invalidManifest()
        return root
    }

    private fun mapping(indent: Int, depth: Int): HeaderMapping {
        headerDepth(depth)
        val result = linkedMapOf<String, HeaderValue>()
        while (lines.getOrNull(next)?.indent == indent) {
            checkSkillCancellation()
            val cursor = HeaderCursor(lines[next++].content)
            val key = cursor.key()
            val value = if (cursor.atEnd()) child(indent, depth + 1) else cursor.lineValue(depth + 1)
            result.putField(key, value)
        }
        return result
    }

    private fun child(parentIndent: Int, depth: Int): HeaderValue {
        val line = lines.getOrNull(next) ?: invalidManifest()
        if (line.indent <= parentIndent) invalidManifest()
        return if (line.isItem) items(line.indent) else HeaderValue.Mapping(mapping(line.indent, depth))
    }

    private fun items(indent: Int): HeaderValue.Items {
        val result = mutableListOf<String>()
        while (lines.getOrNull(next)?.indent == indent) {
            checkSkillCancellation()
            val line = lines[next++]
            if (!line.isItem) invalidManifest()
            result += HeaderCursor(line.content.drop(1)).lineItem()
        }
        return HeaderValue.Items(result)
    }
}
