package com.deepstudent.features.chat.backend

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.chat.api.ChatBudgetConsumption
import com.deepstudent.features.chat.api.ChatBudgetSnapshot
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTokenPricing
import com.deepstudent.features.chat.api.ChatTreeLimits
import com.deepstudent.features.chat.api.ChatTreeUsage
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.backend.application.ChatRunBudgetPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant

class ChatRunBudgetPolicyTest {
    private val startedAt = Instant.parse("2026-11-29T16:00:00Z")
    private val rates = ChatTokenPricing(1_000_000, 2_000_000, 500_000, 3_000_000)
    private val budget = ChatRunBudget("sess_test", maxRounds = 3, maxCostMicrosUsd = 34, pricing = rates)
    private val usage = ChatTurnUsage(
        ChatTurnUsageMetadata("custom", "fixture", "fixture-model", "openai_chat_completions"),
        promptTokens = 12,
        completionTokens = 8,
        totalTokens = 20,
        cachedTokens = 4,
        cacheWriteTokens = 4,
    )

    @Test fun estimateChargesEachCacheBucketExactlyOnce() {
        val reserved = ChatRunBudgetPolicy.reserve(snapshot(), startedAt)
        val settled = ChatRunBudgetPolicy.settle(reserved, usage, rates, startedAt.plusSeconds(1))
        assertEquals(0.000034, checkNotNull(settled.estimatedCostUsd), 1e-12)
        assertEquals(ChatBudgetConsumption(1, 34, false), settled.snapshot.spent)
        assertEquals(12uL, settled.snapshot.tree.tokensIn)
        assertEquals(8uL, settled.snapshot.tree.tokensOut)
        assertEquals(
            "CHAT_BUDGET_COST",
            assertThrows(DstuException::class.java) {
                ChatRunBudgetPolicy.reserve(settled.snapshot, startedAt.plusSeconds(2))
            }.error.code,
        )
    }

    @Test fun discountWithMissingCacheCountLeavesCostUnknown() {
        val reserved = ChatRunBudgetPolicy.reserve(snapshot(), startedAt)
        val settled = ChatRunBudgetPolicy.settle(reserved, usage.copy(cachedTokens = null), rates, startedAt)
        assertNull(settled.estimatedCostUsd)
        assertEquals(ChatBudgetConsumption(1, 0, true), settled.snapshot.spent)
        assertEquals(
            "CHAT_BUDGET_UNKNOWN_COST",
            assertThrows(DstuException::class.java) {
                ChatRunBudgetPolicy.reserve(settled.snapshot, startedAt)
            }.error.code,
        )
    }

    @Test fun noPriceDoesNotMeanZeroAndExplicitFreeDoes() {
        val initial = snapshot(budget.copy(maxCostMicrosUsd = null, pricing = null))
        val free = checkNotNull(ChatRunBudgetPolicy.settle(initial, usage, ChatTokenPricing(0, 0), startedAt).estimatedCostUsd)
        assertEquals(0.0, free, 0.0)
        assertNull(ChatRunBudgetPolicy.settle(initial, usage, null, startedAt).estimatedCostUsd)
    }

    @Test fun downtimeAndTokenCeilingStayInForce() {
        val initial = snapshot(budget.copy(treeLimits = ChatTreeLimits(maxTokens = 20uL, maxWallClockSecs = 2uL)))
        assertEquals(
            "CHAT_BUDGET_TIME",
            assertThrows(DstuException::class.java) {
                ChatRunBudgetPolicy.reserve(initial, startedAt.plusSeconds(3))
            }.error.code,
        )
        val used = ChatRunBudgetPolicy.settle(initial, usage, rates, startedAt).snapshot
        assertEquals(
            "CHAT_BUDGET_TOKENS",
            assertThrows(DstuException::class.java) {
                ChatRunBudgetPolicy.reserve(used, startedAt)
            }.error.code,
        )
    }

    private fun snapshot(limits: ChatRunBudget = budget) = ChatBudgetSnapshot(
        limits,
        ChatTreeUsage(createdAtUnix = startedAt.epochSecond),
        ChatBudgetConsumption(),
    )
}
