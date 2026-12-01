package com.deepstudent.features.chat.api

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import java.time.Instant

/** The shared snapshot carries only the frozen tree counters. The cost and round totals are local. */
data class ChatTreeUsage(
    val toolCalls: ULong = 0uL,
    val tokensIn: ULong = 0uL,
    val tokensOut: ULong = 0uL,
    val wallClockSecs: ULong = 0uL,
    val createdAtUnix: Long,
)

data class ChatBudgetConsumption(val rounds: Long = 0, val costMicrosUsd: Long = 0, val unknownCost: Boolean = false)

data class ChatBudgetSnapshot(val limits: ChatRunBudget, val tree: ChatTreeUsage, val spent: ChatBudgetConsumption)

/** Pure decisions so the storage owner can apply a decision and the corresponding mutation atomically. */
interface ChatBudgetPolicy {
    fun reserve(snapshot: ChatBudgetSnapshot, now: Instant): ChatBudgetSnapshot

    fun reserveToolBatch(snapshot: ChatBudgetSnapshot, count: Int, now: Instant): ChatBudgetSnapshot = throw DstuException(
        DstuError.internal("CHAT_BUDGET_TOOL_RESERVATION_UNSUPPORTED", "chat budget tool batch reservation is not implemented"),
    )

    fun settle(snapshot: ChatBudgetSnapshot, usage: ChatTurnUsage?, pricing: ChatTokenPricing?, now: Instant): ChatBudgetSettlement
}

data class ChatBudgetSettlement(val snapshot: ChatBudgetSnapshot, val estimatedCostUsd: Double?)
