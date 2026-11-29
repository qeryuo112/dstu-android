package com.deepstudent.features.chat.backend

import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.api.ChatUsageSource
import com.deepstudent.features.chat.backend.application.ChatUsageEstimate
import com.deepstudent.features.chat.backend.application.ChatUsageNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatUsageNormalizerTest {
    private val metadata = ChatTurnUsageMetadata("openai-compatible", "small", "config_1", "openai")
    private val normalizer = ChatUsageNormalizer()
    private var estimateCalls = 0

    private fun reported(
        prompt: Long? = null,
        completion: Long? = null,
        total: Long? = null,
        reasoning: Long? = null,
        cached: Long? = null,
        cacheWrite: Long? = null,
        metadata: ChatTurnUsageMetadata = this.metadata,
    ) = ChatTurnUsage(
        metadata = metadata,
        promptTokens = prompt,
        completionTokens = completion,
        totalTokens = total,
        reasoningTokens = reasoning,
        cachedTokens = cached,
        cacheWriteTokens = cacheWrite,
    )

    private fun countingEstimate(): ChatUsageEstimate {
        estimateCalls += 1
        return ChatUsageEstimate(promptTokens = 11, completionTokens = 7)
    }

    @Test fun exactBothCountersStayApiAndPreserveOptionalMeasurements() {
        val result = normalizer.resolve(metadata, reported(12, 34, reasoning = 5, cached = 3, cacheWrite = 2), ::countingEstimate)
        assertEquals(ChatUsageSource.API, result.source)
        assertEquals(12L, result.usage.promptTokens)
        assertEquals(34L, result.usage.completionTokens)
        assertEquals(46L, result.usage.totalTokens)
        assertEquals(5L, result.usage.reasoningTokens)
        assertEquals(3L, result.usage.cachedTokens)
        assertEquals(2L, result.usage.cacheWriteTokens)
        assertEquals(ChatUsageSource.API, result.usage.accounting.source)
        assertEquals(0, estimateCalls)
    }

    @Test fun explicitZeroPromptIsMeasurementNotMissing() {
        val result = normalizer.resolve(metadata, reported(0, 9), ::countingEstimate)
        assertEquals(ChatUsageSource.API, result.source)
        assertEquals(0L, result.usage.promptTokens)
        assertEquals(9L, result.usage.completionTokens)
        assertEquals(9L, result.usage.totalTokens)
        assertEquals(0, estimateCalls)
    }

    @Test fun cacheZeroAndNullStaysDistinguished() {
        val zero = normalizer.resolve(metadata, reported(1, 2, cached = 0, cacheWrite = 0), ::countingEstimate)
        val absent = normalizer.resolve(metadata, reported(1, 2), ::countingEstimate)
        assertEquals(0L, zero.usage.cachedTokens)
        assertEquals(0L, zero.usage.cacheWriteTokens)
        assertNull(absent.usage.cachedTokens)
        assertNull(absent.usage.cacheWriteTokens)
        assertEquals(0, estimateCalls)
    }

    @Test fun missingCompletionDerivesFromConsistentTotalThenEstimatesRest() {
        val derived = normalizer.resolve(metadata, reported(prompt = 12, total = 46), ::countingEstimate)
        assertEquals(ChatUsageSource.API, derived.source)
        assertEquals(12L, derived.usage.promptTokens)
        assertEquals(34L, derived.usage.completionTokens)
        assertEquals(46L, derived.usage.totalTokens)
        assertEquals(0, estimateCalls)

        estimateCalls = 0
        val mixed = normalizer.resolve(metadata, reported(prompt = 12), ::countingEstimate)
        assertEquals(ChatUsageSource.MIXED, mixed.source)
        assertEquals(12L, mixed.usage.promptTokens)
        assertEquals(7L, mixed.usage.completionTokens)
        assertEquals(19L, mixed.usage.totalTokens)
        assertEquals(1, estimateCalls)
    }

    @Test fun inconsistentReportTotalIsRecomputedAsCheckedSum() {
        val result = normalizer.resolve(metadata, reported(12, 34, total = 50), ::countingEstimate)
        assertEquals(ChatUsageSource.API, result.source)
        assertEquals(12L, result.usage.promptTokens)
        assertEquals(34L, result.usage.completionTokens)
        assertEquals(46L, result.usage.totalTokens)
        assertEquals(0, estimateCalls)
    }

    @Test fun totalBelowKnownCountIsNotDerivableSoMissingSideIsEstimated() {
        val result = normalizer.resolve(metadata, reported(prompt = 12, total = 5), ::countingEstimate)
        assertEquals(ChatUsageSource.MIXED, result.source)
        assertEquals(12L, result.usage.promptTokens)
        assertEquals(7L, result.usage.completionTokens)
        assertEquals(19L, result.usage.totalTokens)
        assertEquals(1, estimateCalls)
    }

    @Test fun missingBothCountersUseLazyHeuristicOnce() {
        val result = normalizer.resolve(metadata, null, ::countingEstimate)
        assertEquals(ChatUsageSource.HEURISTIC, result.source)
        assertEquals(11L, result.usage.promptTokens)
        assertEquals(7L, result.usage.completionTokens)
        assertEquals(18L, result.usage.totalTokens)
        assertNull(result.usage.reasoningTokens)
        assertNull(result.usage.cachedTokens)
        assertNull(result.usage.cacheWriteTokens)
        assertEquals(ChatUsageSource.HEURISTIC, result.usage.accounting.source)
        assertEquals(1, estimateCalls)
    }

    @Test fun provenanceNeverLabelsEstimatesAsApi() {
        val heuristic = normalizer.resolve(metadata, null, ::countingEstimate)
        val mixed = normalizer.resolve(metadata, reported(prompt = 40), ::countingEstimate)
        assertEquals(ChatUsageSource.HEURISTIC, heuristic.source)
        assertEquals("heuristic", heuristic.source.wireValue)
        assertEquals(ChatUsageSource.MIXED, mixed.source)
        assertEquals("mixed", mixed.source.wireValue)
        assertEquals(2, estimateCalls)
    }

    @Test fun matchingMaximumTotalCanDeriveAnExplicitZero() {
        val result = normalizer.resolve(metadata, reported(prompt = Long.MAX_VALUE, total = Long.MAX_VALUE), ::countingEstimate)
        assertEquals(ChatUsageSource.API, result.source)
        assertEquals(0L, result.usage.completionTokens)
        assertEquals(Long.MAX_VALUE, result.usage.totalTokens)
        assertEquals(0, estimateCalls)
    }

    @Test fun mismatchedUsageMetadataFailsWithRedactedError() {
        val other = ChatTurnUsageMetadata("openai-compatible", "other", "config_1", "openai")
        val failure = assertThrows(IllegalStateException::class.java) {
            normalizer.resolve(metadata, reported(12, 34, metadata = other), ::countingEstimate)
        }
        assertEquals("chat usage normalization rejected: usage metadata mismatch", failure.message)
        assertEquals(0, estimateCalls)
    }

    @Test fun overflowFailsWithFixedRedactedError() {
        val exact = assertThrows(IllegalStateException::class.java) {
            normalizer.resolve(metadata, reported(Long.MAX_VALUE, 1), ::countingEstimate)
        }
        assertEquals("chat usage normalization rejected: usage total overflow", exact.message)
        assertEquals(0, estimateCalls)

        val mixed = assertThrows(IllegalStateException::class.java) {
            normalizer.resolve(metadata, reported(prompt = Long.MAX_VALUE), ::countingEstimate)
        }
        assertEquals(exact.message, mixed.message)
        assertEquals(1, estimateCalls)
    }
}
