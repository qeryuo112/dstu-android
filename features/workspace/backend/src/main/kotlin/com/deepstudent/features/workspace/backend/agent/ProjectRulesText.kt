package com.deepstudent.features.workspace.backend.agent

import com.deepstudent.core.common.id.RustText
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

object ProjectRulesText {
    const val FILE_NAME = "AGENTS.md"
    const val MAX_INPUT_BYTES = 256 * 1024
    private const val MAX_CHARS = 6000
    private val commentStart = Regex("<!--")
    private val commentEnd = Regex("-->")
    private val scriptStart = Regex("<script", RegexOption.IGNORE_CASE)
    private val scriptEnd = Regex("</script>", RegexOption.IGNORE_CASE)

    fun decode(bytes: ByteArray): String? {
        if (bytes.size > MAX_INPUT_BYTES) return null
        val decoded = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        val commentsRemoved = decoded.stripPairs(commentStart, commentEnd) { it }
        val cleaned = RustText.trim(commentsRemoved.stripPairs(scriptStart, scriptEnd, commentsRemoved::scriptOpeningEnd))
        if (cleaned.isEmpty()) return null
        if (cleaned.codePointCount(0, cleaned.length) <= MAX_CHARS) return cleaned
        return cleaned.substring(0, cleaned.offsetByCodePoints(0, MAX_CHARS)) + "…（已截断）"
    }
}

/** Find disjoint spans: an unterminated opening is kept, without rescanning the whole suffix. */
private fun String.stripPairs(start: Regex, end: Regex, openingEnd: (Int) -> Int): String = buildString {
    var keptFrom = 0
    var opening = start.find(this@stripPairs)
    while (opening != null) {
        var next = opening.range.last + 1
        val contents = openingEnd(next)
        if (contents != WORD_CONTINUES) {
            val closing = end.find(this@stripPairs, contents) ?: break
            append(this@stripPairs, keptFrom, opening.range.first)
            keptFrom = closing.range.last + 1
            next = keptFrom
        }
        opening = start.find(this@stripPairs, next)
    }
    append(this@stripPairs, keptFrom, this@stripPairs.length)
}

private const val WORD_CONTINUES = -2

private fun String.scriptOpeningEnd(afterTag: Int): Int {
    if (afterTag == length) return length
    if (scriptWord(codePointAt(afterTag))) return WORD_CONTINUES
    val bracket = indexOf('>', afterTag)
    return if (bracket < 0) length else bracket + 1
}

// Rust's Unicode word boundary also includes marks, connector punctuation and join controls.
private fun scriptWord(code: Int): Boolean = Character.isAlphabetic(code) || when (Character.getType(code)) {
    Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(),
    Character.DECIMAL_DIGIT_NUMBER.toInt(), Character.CONNECTOR_PUNCTUATION.toInt(),
    -> true

    else -> code == 0x200c || code == 0x200d
}
