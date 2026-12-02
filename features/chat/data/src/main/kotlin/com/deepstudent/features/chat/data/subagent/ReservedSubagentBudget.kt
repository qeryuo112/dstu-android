package com.deepstudent.features.chat.data.subagent

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.chat.api.ChatBudgetConsumption
import com.deepstudent.features.chat.api.ChatBudgetSnapshot
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTreeUsage
import com.deepstudent.features.chat.api.subagent.SubagentDenial
import com.deepstudent.features.chat.api.subagent.SubagentQuota
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.backend.application.ChatRunBudgetPolicy
import java.time.Instant

/** Private projection of reservations, never written to the actual S3.11 usage ledger. */
internal data class ReservedSubagentBudget(val rounds: Long = 0, val tokens: ULong = 0uL, val tools: ULong = 0uL) {
    fun reserve(limits: ChatRunBudget, quota: SubagentQuota, openedAt: Instant, now: Instant): ReservedSubagentBudget {
        val snapshot = ChatBudgetSnapshot(
            limits,
            ChatTreeUsage(toolCalls = tools, tokensIn = tokens, createdAtUnix = openedAt.epochSecond),
            ChatBudgetConsumption(rounds = rounds),
        )
        val reserved = policy { ChatRunBudgetPolicy.reserve(snapshot, now) }
        if (rounds == Long.MAX_VALUE) throw SubagentRejected(SubagentDenial.ROUNDS)
        if (quota.tokens > limits.treeLimits.maxTokens - tokens) throw SubagentRejected(SubagentDenial.TOKENS)
        val toolLimit = if (quota.toolCalls == 0) {
            tools
        } else {
            policy {
                ChatRunBudgetPolicy.reserveToolBatch(reserved, quota.toolCalls, now).tree.toolCalls
            }
        }
        return ReservedSubagentBudget(reserved.spent.rounds, tokens + quota.tokens, toolLimit)
    }
}

private inline fun <T> policy(block: () -> T): T = try {
    block()
} catch (denied: DstuException) {
    throw SubagentRejected(
        when (denied.error.code) {
            "CHAT_BUDGET_TIME" -> SubagentDenial.TIME
            "CHAT_BUDGET_TOKENS" -> SubagentDenial.TOKENS
            "CHAT_BUDGET_ROUNDS" -> SubagentDenial.ROUNDS
            "CHAT_BUDGET_TOOL_CALLS" -> SubagentDenial.TOOL_CALLS
            "CHAT_BUDGET_COST", "CHAT_BUDGET_UNKNOWN_COST" -> SubagentDenial.COST
            else -> throw denied
        },
    )
}
