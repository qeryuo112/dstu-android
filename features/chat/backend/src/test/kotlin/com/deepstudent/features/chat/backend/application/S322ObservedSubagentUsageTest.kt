package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.api.ChatUsageSource
import com.deepstudent.services.providers.api.ProviderUsage
import org.junit.Assert.assertEquals
import org.junit.Test

class S322ObservedSubagentUsageTest {
    @Test fun childUsageIsNormalizedOncePerRunInParentVariant() {
        val identity = ChatTurnUsageMetadata("test", "model", "config", "adapter")
        val observed = ObservedModelUsage(ChatUsageNormalizer(), identity, TaskId.parse("task_s322_usage"))
        for (input in listOf(2L, 3L)) {
            val parent = ChatTurnUsage(identity, input, 1, input + 1, reasoningTokens = 0, cachedTokens = 0, cacheWriteTokens = 0)
            observed.observe(100, parent, 100)
        }
        val reported = ProviderUsage(
            inputTokens = 4,
            outputTokens = 2,
            totalTokens = 6,
            reasoningTokens = 1,
            cachedInputTokens = 1,
            cacheWriteInputTokens = 2,
        )
        repeat(2) { observed.observeSubagentUsage("run_s322_api", 100, 100, reported) }
        val measured = checkNotNull(observed.total)
        assertEquals(identity, measured.metadata)
        assertEquals(9L, measured.promptTokens)
        assertEquals(4L, measured.completionTokens)
        assertEquals(13L, measured.totalTokens)
        assertEquals(1L, measured.reasoningTokens)
        assertEquals(1L, measured.cachedTokens)
        assertEquals(2L, measured.cacheWriteTokens)
        assertEquals(ChatUsageSource.API, measured.accounting.source)

        observed.observeSubagentUsage("run_s322_estimated", 1, 1, null)
        val mixed = checkNotNull(observed.total)
        assertEquals(10L, mixed.promptTokens)
        assertEquals(5L, mixed.completionTokens)
        assertEquals(15L, mixed.totalTokens)
        assertEquals(ChatUsageSource.MIXED, mixed.accounting.source)
    }
}
