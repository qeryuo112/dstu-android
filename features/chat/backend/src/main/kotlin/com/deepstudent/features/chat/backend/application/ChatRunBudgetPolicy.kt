package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.chat.api.ChatBudgetConsumption
import com.deepstudent.features.chat.api.ChatBudgetPolicy
import com.deepstudent.features.chat.api.ChatBudgetSettlement
import com.deepstudent.features.chat.api.ChatBudgetSnapshot
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTokenPricing
import com.deepstudent.features.chat.api.ChatTreeUsage
import com.deepstudent.features.chat.api.ChatTurnUsage
import java.math.BigInteger
import java.time.Instant

object ChatRunBudgetPolicy : ChatBudgetPolicy {
    override fun reserve(snapshot: ChatBudgetSnapshot, now: Instant): ChatBudgetSnapshot {
        val limits = snapshot.limits
        val tree = snapshot.tree.withElapsed(now)
        val spent = snapshot.spent
        val cause = when {
            tree.wallClockSecs > limits.treeLimits.maxWallClockSecs -> "TIME"
            tree.tokensIn.saturatingPlus(tree.tokensOut) >= limits.treeLimits.maxTokens -> "TOKENS"
            limits.maxRounds?.let { spent.rounds >= it } == true -> "ROUNDS"
            else -> costDenial(spent, limits)
        }
        if (cause != null) throw DstuException(DstuError.unavailable("CHAT_BUDGET_$cause", "chat budget does not permit another call"))
        return snapshot.copy(tree = tree, spent = spent.copy(rounds = spent.rounds.saturatingPlus(1)))
    }

    override fun reserveToolBatch(snapshot: ChatBudgetSnapshot, count: Int, now: Instant): ChatBudgetSnapshot {
        require(count > 0) { "empty tool batch" }
        val limits = snapshot.limits.treeLimits
        val tree = snapshot.tree.withElapsed(now)
        val requested = count.toULong()
        val cause = when {
            tree.wallClockSecs > limits.maxWallClockSecs -> "TIME"
            tree.toolCalls > limits.maxToolCalls || requested > limits.maxToolCalls - tree.toolCalls -> "TOOL_CALLS"
            else -> null
        }
        if (cause != null) throw DstuException(DstuError.unavailable("CHAT_BUDGET_$cause", "chat budget does not permit this tool batch"))
        return snapshot.copy(tree = tree.copy(toolCalls = tree.toolCalls + requested))
    }

    private fun costDenial(spent: ChatBudgetConsumption, limits: ChatRunBudget): String? {
        val ceiling = limits.maxCostMicrosUsd ?: return null
        return when {
            spent.costMicrosUsd >= ceiling -> "COST"
            spent.unknownCost || limits.pricing == null -> "UNKNOWN_COST"
            else -> null
        }
    }

    override fun settle(
        snapshot: ChatBudgetSnapshot,
        usage: ChatTurnUsage?,
        pricing: ChatTokenPricing?,
        now: Instant,
    ): ChatBudgetSettlement {
        val completed = snapshot.tree.withElapsed(now).copy(
            tokensIn = snapshot.tree.tokensIn.saturatingPlus(usage?.promptTokens?.toULong() ?: 0uL),
            tokensOut = snapshot.tree.tokensOut.saturatingPlus(usage?.completionTokens?.toULong() ?: 0uL),
        )
        val cost = if (pricing != null && usage != null) usdMicros(usage, pricing) else null
        val spent = snapshot.spent.copy(
            costMicrosUsd = snapshot.spent.costMicrosUsd.saturatingPlus(cost ?: 0),
            unknownCost = snapshot.spent.unknownCost || cost == null,
        )
        return ChatBudgetSettlement(snapshot.copy(tree = completed, spent = spent), cost?.div(1_000_000.0))
    }

    private fun usdMicros(usage: ChatTurnUsage, pricing: ChatTokenPricing): Long? {
        val input = usage.promptTokens ?: return null
        val output = usage.completionTokens ?: return null
        val cacheCost = inputCost(input, usage, pricing) ?: return null
        val numerator = cacheCost + price(output, pricing.outputMicrosPerMillion)
        val micros = (numerator + ONE_MILLION - BigInteger.ONE) / ONE_MILLION
        return micros.min(LONG_MAX).toLong()
    }

    private fun inputCost(input: Long, usage: ChatTurnUsage, pricing: ChatTokenPricing): BigInteger? {
        val hit = pricing.cacheHitMicrosPerMillion ?: pricing.inputMicrosPerMillion
        val write = pricing.cacheWriteMicrosPerMillion ?: pricing.inputMicrosPerMillion
        val base = pricing.inputMicrosPerMillion
        val hitTokens = pricedCacheTokens(hit, base, usage.cachedTokens) ?: return null
        val writeTokens = pricedCacheTokens(write, base, usage.cacheWriteTokens) ?: return null
        if (hitTokens > input || writeTokens > input - hitTokens) return null
        return price(input - hitTokens - writeTokens, base) + price(hitTokens, hit) + price(writeTokens, write)
    }

    private fun pricedCacheTokens(rate: Long, base: Long, reported: Long?): Long? = if (rate == base) 0L else reported

    private fun ChatTreeUsage.withElapsed(now: Instant): ChatTreeUsage = copy(
        wallClockSecs = maxOf(wallClockSecs, elapsedSeconds(now.epochSecond, createdAtUnix)),
    )

    private fun elapsedSeconds(now: Long, created: Long): ULong = if (now <= created) 0uL else now.toULong() - created.toULong()

    private fun price(tokens: Long, rate: Long): BigInteger = tokens.toBigInteger() * rate.toBigInteger()
    private fun Long.saturatingPlus(value: Long): Long = if (Long.MAX_VALUE - this < value) Long.MAX_VALUE else this + value
    private fun ULong.saturatingPlus(value: ULong): ULong = if (ULong.MAX_VALUE - this < value) ULong.MAX_VALUE else this + value
    private val LONG_MAX = Long.MAX_VALUE.toBigInteger()
    private val ONE_MILLION = 1_000_000.toBigInteger()
}
