package com.deepstudent.services.providers.api

import java.util.Locale

/**
 * Byte-pair vocabularies usable for offline token counts. The frozen desktop
 * tokenizer (`host/platform/native/tokenizer/core.ts`, ported from
 * `dstu-util/src/utils/token_budget.rs`) selects between exactly these two.
 */
enum class TokenEncoding(val wireName: String) {
    CL100K_BASE("cl100k_base"),
    O200K_BASE("o200k_base"),
    ;

    companion object {
        fun fromWire(value: String?): TokenEncoding? {
            val normalized = value?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

/**
 * How a token count was produced.
 *
 * - [PRECISE]: real BPE count on a declared vocabulary, valid for inputs at or
 *   below the 8000-character sampling threshold, for the encoding explicitly
 *   selected for the model. Never valid for unknown models whose true runtime
 *   vocabulary differs — the count is tied to the declared encoding, not to
 *   what a provider may actually run.
 * - [SAMPLED]: above the threshold the frozen head/middle/tail sampling
 *   extrapolates a safety estimate. This is NOT an exact count; the field name
 *   and wire value keep that explicit.
 * - [HEURISTIC]: the f32 per-code-point estimate; vocabulary-independent.
 *
 * None of these are provider-reported usage. Context estimates only.
 */
enum class TokenCountSource(val wireName: String) {
    PRECISE("precise"),
    SAMPLED("sampled"),
    HEURISTIC("heuristic"),
}

/**
 * One token count result. `encoding` is null unless the count came from a
 * declared vocabulary (PRECISE or SAMPLED).
 */
data class TokenCount(val count: Long, val source: TokenCountSource, val encoding: TokenEncoding? = null) {
    init {
        require(count >= 0) { "negative token count" }
        require(
            source == TokenCountSource.HEURISTIC || encoding != null,
        ) { "vocabulary count requires an encoding" }
        require(
            source != TokenCountSource.HEURISTIC || encoding == null,
        ) { "heuristic count must not claim an encoding" }
    }

    override fun toString(): String = "TokenCount(count=$count, source=${source.wireName}, encoding=${encoding?.wireName ?: "none"})"
}

/**
 * Offline tokenizer contract (S3.14 candidate). Mirrors the frozen
 * `NativeTokenizer` API: [encode] returns token ids from the real vocabulary,
 * [count] mirrors `estimateTokensWithModel` including the 8000-character
 * head/middle/tail sampling cap, and [estimateHeuristic] is the f32
 * per-code-point fallback. All operations are suspending and periodically
 * check for cancellation; cancelling propagates
 * `kotlin.coroutines.cancellation.CancellationException` normally.
 *
 * The encoding for a model hint is a desktop-compatible heuristic
 * ([pickEncoding]); a count tied to that encoding describes the declared
 * vocabulary, not the unknown model's true runtime tokenizer.
 */
interface TokenizerPort {
    /** Exact ids for [text] using the encoding [pickEncoding] selects for [modelHint]. */
    suspend fun encode(text: String, modelHint: String? = null): List<Int>

    /**
     * Token count with the frozen sampling cap: PRECISE at or below 8000
     * characters, SAMPLED above it. The SAMPLED value is a safety estimate and
     * never under-reports the densest sampled segment.
     */
    suspend fun count(text: String, modelHint: String? = null): TokenCount

    /** `token_budget.rs::estimate_tokens` f32 heuristic, independent of vocabularies. */
    suspend fun estimateHeuristic(text: String): TokenCount

    /** `token_budget.rs::pick_encoding`: model family -> declared vocabulary. */
    fun pickEncoding(modelHint: String?): TokenEncoding
}

/**
 * Fixed reason a tokenizer operation failed. Cancellation is not a failure:
 * it propagates as CancellationException and never lands here.
 */
enum class TokenizerFailureCode(val fixedMessage: String) {
    VOCAB_UNAVAILABLE("tokenizer vocabulary is unavailable"),
    VOCAB_CORRUPT("tokenizer vocabulary failed verification"),
    TEXT_TOO_LARGE("tokenizer input exceeds the configured limit"),
    INTERNAL("tokenizer operation failed"),
}

class TokenizerException(val code: TokenizerFailureCode) : Exception(code.fixedMessage)
