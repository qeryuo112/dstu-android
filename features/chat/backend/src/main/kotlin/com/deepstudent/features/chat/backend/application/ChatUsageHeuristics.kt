package com.deepstudent.features.chat.backend.application

import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnBlockKind
import com.deepstudent.features.chat.api.ChatTurnRequest

/**
 * Frozen desktop heuristic token estimation (`dstu-util/src/utils/token_budget.rs::estimate_tokens`,
 * mirrored by `chat-pipeline/token-budget.ts` without the production tokenizer): per-code-point
 * weights accumulated in f32, then rounded with a floor of one. It estimates only the counts the
 * provider did not report and never claims an API measurement.
 */
internal object ChatUsageHeuristics {
    /**
     * Desktop `get_or_estimate_usage` for the single-user-message turn: `user: $prompt\n` plus the
     * per-message framing tokens, and the visible body and thinking each estimated then summed.
     */
    fun estimateTurn(request: ChatTurnRequest, blocks: List<ChatTurnBlock>, compiledInput: Long? = null): ChatUsageEstimate {
        val visible = blocks.filter { it.kind == ChatTurnBlockKind.CONTENT }.joinToString("") { it.text }
        val thinking = blocks.filter { it.kind == ChatTurnBlockKind.THINKING }.joinToString("") { it.text }
        return ChatUsageEstimate(
            promptTokens = compiledInput ?: (estimateTokens("user: ${request.prompt}\n") + FRAMING_TOKENS_PER_MESSAGE),
            completionTokens = estimateTokens(visible) + estimateTokens(thinking),
        )
    }

    fun estimateTokens(text: String): Long {
        if (text.isEmpty()) return 0L
        var sum = 0f
        var index = 0
        while (index < text.length) {
            val codePoint = Character.codePointAt(text, index)
            index += Character.charCount(codePoint)
            sum += weight(codePoint)
        }
        return maxOf(1L, Math.round(sum).toLong())
    }

    private fun weight(codePoint: Int): Float = when {
        codePoint <= 0x7f -> when {
            isAsciiAlphanumeric(codePoint) -> 0.25f
            isAsciiWhitespace(codePoint) -> 0.05f
            else -> 0.3f
        }

        isCjk(codePoint) || isKana(codePoint) || isHangul(codePoint) -> 1f

        else -> 0.8f
    }

    private fun isAsciiAlphanumeric(codePoint: Int): Boolean = codePoint in 0x30..0x39 || codePoint in 0x41..0x5a || codePoint in 0x61..0x7a

    /** char::is_ascii_whitespace: space, tab, LF, FF, CR (not VT U+000B). */
    private fun isAsciiWhitespace(codePoint: Int): Boolean = codePoint == 0x20 || (codePoint in 0x09..0x0d && codePoint != 0x0b)

    private fun isCjk(codePoint: Int): Boolean =
        codePoint in 0x4e00..0x9fff || codePoint in 0x3400..0x4dbf || codePoint in 0x20000..0x2a6df ||
            codePoint in 0x2a700..0x2b73f || codePoint in 0x2b740..0x2b81f || codePoint in 0x2b820..0x2ceaf ||
            codePoint in 0x2ceb0..0x2ebef || codePoint in 0xf900..0xfaff

    private fun isKana(codePoint: Int): Boolean = codePoint in 0x3040..0x309f || codePoint in 0x30a0..0x30ff

    private fun isHangul(codePoint: Int): Boolean = codePoint in 0xac00..0xd7af || codePoint in 0x1100..0x11ff ||
        codePoint in 0xa960..0xa97f || codePoint in 0xd7b0..0xd7ff

    private const val FRAMING_TOKENS_PER_MESSAGE = 4L
}
