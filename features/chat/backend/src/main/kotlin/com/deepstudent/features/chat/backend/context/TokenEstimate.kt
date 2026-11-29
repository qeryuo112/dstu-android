package com.deepstudent.features.chat.backend.context

/**
 * Frozen desktop token_budget.rs::estimate_tokens — heuristic token estimation
 * with f32 accumulation, then round and max(1). `Math.fround` semantics are
 * reproduced with Float arithmetic so counts match the Rust heuristic path
 * bit for bit. S3.12 ships this only as the default counter of the narrow
 * suspend counting port; a real tokenizer adapter stays a later unit.
 */
object TokenEstimate {

    private fun isCjk(cp: Int): Boolean = cp in 0x4e00..0x9fff || cp in 0x3400..0x4dbf ||
        cp in 0x20000..0x2a6df || cp in 0x2a700..0x2b73f || cp in 0x2b740..0x2b81f ||
        cp in 0x2b820..0x2ceaf || cp in 0x2ceb0..0x2ebef || cp in 0xf900..0xfaff

    private fun isKana(cp: Int): Boolean = cp in 0x3040..0x309f || cp in 0x30a0..0x30ff

    private fun isHangul(cp: Int): Boolean = cp in 0xac00..0xd7af || cp in 0x1100..0x11ff ||
        cp in 0xa960..0xa97f || cp in 0xd7b0..0xd7ff

    private fun isAsciiAlphanumeric(cp: Int): Boolean = cp in 0x30..0x39 || cp in 0x41..0x5a || cp in 0x61..0x7a

    /** char::is_ascii_whitespace: space, tab, LF, FF, CR — not VT U+000B. */
    private fun isAsciiWhitespace(cp: Int): Boolean = cp == 0x20 || (cp in 0x09..0x0d && cp != 0x0b)

    /** f32 accumulation preserved: every intermediate stays in Float precision. */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var sum = 0.0f
        var index = 0
        while (index < text.length) {
            val cp = text.codePointAt(index)
            sum += weight(cp)
            index += Character.charCount(cp)
        }
        return maxOf(1, Math.round(sum))
    }

    private fun weight(cp: Int): Float = when {
        isAsciiAlphanumeric(cp) -> 0.25f
        isAsciiWhitespace(cp) -> 0.05f
        cp <= 0x7f -> 0.3f
        isCjk(cp) || isKana(cp) || isHangul(cp) -> 1.0f
        else -> 0.8f
    }
}
