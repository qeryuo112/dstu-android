package com.deepstudent.services.providers.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.services.providers.api.TokenCount
import com.deepstudent.services.providers.api.TokenCountSource
import com.deepstudent.services.providers.api.TokenEncoding
import com.deepstudent.services.providers.api.TokenizerException
import com.deepstudent.services.providers.api.TokenizerFailureCode
import com.deepstudent.services.providers.api.TokenizerPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.util.Locale
import java.util.regex.Matcher
import kotlin.coroutines.coroutineContext

/** Counts a chosen vocabulary, not a provider's actual billable usage. */
class TiktokenTokenizer(
    private val logger: Logger = NoopLogger,
    private val vocabFor: suspend (TokenEncoding) -> TokenizerVocab = TokenizerVocabLoader()::load,
) : TokenizerPort {
    override fun pickEncoding(modelHint: String?): TokenEncoding {
        val model = modelHint?.lowercase(Locale.ROOT) ?: return TokenEncoding.CL100K_BASE
        return if (O200K_FAMILIES.any(model::contains) || O_SERIES.any { hasBoundary(model, it) }) {
            TokenEncoding.O200K_BASE
        } else {
            TokenEncoding.CL100K_BASE
        }
    }

    override suspend fun encode(text: String, modelHint: String?): List<Int> {
        // Explicit exact encoding has a tighter bound than the sampled count API.
        validate(text, MAX_EXACT_INPUT_UNITS)
        return encodeIds(text, vocabFor(pickEncoding(modelHint)))
    }

    override suspend fun count(text: String, modelHint: String?): TokenCount = measured("count") {
        validate(text, MAX_COUNT_INPUT_UNITS)
        val encoding = pickEncoding(modelHint)
        val vocabulary = vocabFor(encoding)
        val size = text.codePointCount(0, text.length)
        if (size <= SAMPLE_THRESHOLD) {
            TokenCount(encodeIds(text, vocabulary).size.toLong(), TokenCountSource.PRECISE, encoding)
        } else {
            TokenCount(sample(text, size, vocabulary), TokenCountSource.SAMPLED, encoding)
        }
    }

    override suspend fun estimateHeuristic(text: String): TokenCount = measured("estimate") {
        validate(text, MAX_COUNT_INPUT_UNITS)
        val context = coroutineContext
        TokenCount(HeuristicEstimate.estimate(text) { context.ensureActive() }, TokenCountSource.HEURISTIC)
    }

    private suspend fun sample(text: String, size: Int, vocabulary: TokenizerVocab): Long {
        val head = countWindow(text, 0, vocabulary)
        val middle = countWindow(text, (size - SAMPLE_SIZE) / 2, vocabulary)
        val tail = countWindow(text, size - SAMPLE_SIZE, vocabulary)
        val density = maxOf(head, middle, tail).toDouble() / SAMPLE_SIZE
        return maxOf((head + middle + tail).toLong(), Math.round(density * size * SAMPLE_MARGIN))
    }

    private suspend fun countWindow(text: String, offset: Int, vocabulary: TokenizerVocab): Int {
        coroutineContext.ensureActive()
        val start = text.offsetByCodePoints(0, offset)
        val end = text.offsetByCodePoints(start, SAMPLE_SIZE)
        return encodeIds(text.substring(start, end), vocabulary).size
    }

    private suspend fun encodeIds(text: String, vocab: TokenizerVocab): List<Int> {
        val ids = ArrayList<Int>()
        val specials = vocab.specialPattern.matcher(text)
        var start = 0
        while (specials.find()) {
            appendPlain(text, start, specials.start(), vocab, ids)
            ids += vocab.specials.getValue(specials.group())
            start = specials.end()
        }
        appendPlain(text, start, text.length, vocab, ids)
        coroutineContext.ensureActive()
        return ids
    }

    private suspend fun appendPlain(text: String, start: Int, end: Int, vocab: TokenizerVocab, ids: MutableList<Int>) {
        coroutineContext.ensureActive()
        if (start == end) return
        // The Rust expression is applied to the plain segment, not across special-token boundaries.
        val matches = vocab.chunkPattern.matcher(text.substring(start, end))
        var offset = 0
        while (matches.find()) {
            coroutineContext.ensureActive()
            appendMatch(matches, offset, vocab, ids)
            offset = matches.end()
        }
        if (offset != end - start) throw TokenizerException(TokenizerFailureCode.INTERNAL)
    }

    private suspend fun appendMatch(matches: Matcher, offset: Int, vocab: TokenizerVocab, ids: MutableList<Int>) {
        if (matches.start() != offset) throw TokenizerException(TokenizerFailureCode.INTERNAL)
        val text = matches.group()
        BpeChunker(text.encodeToByteArray(), vocab).appendTo(ids)
    }

    private inline fun measured(stage: String, count: () -> TokenCount): TokenCount {
        val started = System.nanoTime()
        try {
            return count().also { record(stage, it.source.wireName, started) }
        } catch (failure: CancellationException) {
            record(stage, "cancelled", started)
            throw failure
        } catch (failure: Exception) {
            record(stage, "failed", started)
            throw failure
        }
    }

    private fun record(stage: String, outcome: String, start: Long) {
        val fields = JsonValue.Object.Builder().put("owner", "services/providers/backend")
            .put("stage", stage).put("outcome", outcome).put("duration_ms", (System.nanoTime() - start) / 1_000_000)
        runCatching { logger.log(LogRecord(LogLevel.DEBUG, "providers.tokenizer", fields = fields.build())) }
    }

    private companion object {
        const val SAMPLE_THRESHOLD = 8_000
        const val SAMPLE_SIZE = 2_000
        const val SAMPLE_MARGIN = 1.1
        const val MAX_COUNT_INPUT_UNITS = 2_000_000
        const val MAX_EXACT_INPUT_UNITS = 64_000
        val O200K_FAMILIES = listOf("o200k", "gpt-4o", "gpt-4.1", "gpt-4.5", "gpt-5")
        val O_SERIES = listOf("o1", "o3", "o4")

        fun hasBoundary(model: String, prefix: String): Boolean {
            val index = model.indexOf(prefix)
            return index >= 0 && (index == 0 || (model[index - 1] !in 'a'..'z' && model[index - 1] !in '0'..'9'))
        }

        fun validate(text: String, maxUnits: Int) {
            if (text.length > maxUnits) throw TokenizerException(TokenizerFailureCode.TEXT_TOO_LARGE)
        }
    }
}

/** The native and pipeline references differ only in their vertical-tab treatment. */
object HeuristicEstimate {
    fun estimate(text: String, checkpoint: () -> Unit = {}): Long = weightedEstimate(text, true, checkpoint)
}

object PipelineHeuristicEstimate {
    fun estimate(text: String): Long = weightedEstimate(text, false) {}
}

private fun weightedEstimate(text: String, withVerticalTab: Boolean, checkpoint: () -> Unit): Long {
    if (text.isEmpty()) return 0
    var index = 0
    var visited = 0
    var sum = 0f
    while (index < text.length) {
        if (visited++ % 1024 == 0) checkpoint()
        val cp = text.codePointAt(index)
        sum = (sum.toDouble() + weight(cp, withVerticalTab)).toFloat()
        index += Character.charCount(cp)
    }
    checkpoint()
    return maxOf(1, Math.round(sum)).toLong()
}

private fun weight(cp: Int, withVerticalTab: Boolean): Double = when {
    ALPHANUMERIC.any { cp in it } -> 0.25
    cp == 0x0b && withVerticalTab -> 0.05
    cp in ASCII_WHITESPACE -> 0.05
    cp < 0x80 -> 0.3
    EAST_ASIAN_RANGES.any { cp in it } -> 1.0
    else -> 0.8
}

private val ALPHANUMERIC = listOf(0x30..0x39, 0x41..0x5a, 0x61..0x7a)
private val ASCII_WHITESPACE = setOf(0x20, 0x09, 0x0a, 0x0c, 0x0d)
private val EAST_ASIAN_RANGES = listOf(
    0x4e00..0x9fff, 0x3400..0x4dbf, 0x20000..0x2a6df, 0x2a700..0x2b73f, 0x2b740..0x2b81f,
    0x2b820..0x2ceaf, 0x2ceb0..0x2ebef, 0xf900..0xfaff, 0x3040..0x309f, 0x30a0..0x30ff,
    0xac00..0xd7af, 0x1100..0x11ff, 0xa960..0xa97f, 0xd7b0..0xd7ff,
)
