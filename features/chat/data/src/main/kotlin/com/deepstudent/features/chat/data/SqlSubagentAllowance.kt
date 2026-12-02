package com.deepstudent.features.chat.data

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.chat.api.ChatBudgetSnapshot
import com.deepstudent.features.chat.backend.application.ChatSubagentAllowance
import com.deepstudent.features.chat.backend.application.ChatSubagentAllowanceRequest
import java.math.BigInteger
import java.time.Duration
import java.time.Instant

internal fun ChatBudgetSnapshot.subagentAllowance(request: ChatSubagentAllowanceRequest, at: Instant): ChatSubagentAllowance {
    val cap = limits.treeLimits.maxTokens
    val afterInput = cap - minOf(cap, tree.tokensIn)
    val available = afterInput - minOf(afterInput, tree.tokensOut)
    if (request.maxTokens > available) subagentBudgetDenied("TOKENS")
    requireSubagentCost(request.maxTokens)
    val wallLimit = limits.treeLimits.maxWallClockSecs
    val deadline = rootDeadline(tree.createdAtUnix, wallLimit)
    val wallLeft = wallLimit - minOf(wallLimit, tree.wallClockSecs)
    return ChatSubagentAllowance(limits, deadline, workerMillis(request.maxWorkerMillis, deadline, wallLeft, at), request.maxTokens)
}

private fun ChatBudgetSnapshot.requireSubagentCost(tokens: ULong) {
    val limit = limits.maxCostMicrosUsd ?: return
    val price = limits.pricing ?: subagentBudgetDenied("UNKNOWN_COST")
    if (spent.unknownCost) subagentBudgetDenied("UNKNOWN_COST")
    val highestRate = maxOf(
        price.inputMicrosPerMillion,
        price.outputMicrosPerMillion,
        price.cacheHitMicrosPerMillion ?: price.inputMicrosPerMillion,
        price.cacheWriteMicrosPerMillion ?: price.inputMicrosPerMillion,
    )
    val costCeiling =
        (BigInteger(tokens.toString()) * highestRate.toBigInteger() + TOKENS_PER_MILLION - BigInteger.ONE) / TOKENS_PER_MILLION
    if (spent.costMicrosUsd.toBigInteger() + costCeiling > limit.toBigInteger()) subagentBudgetDenied("COST")
}

private fun rootDeadline(createdAtUnix: Long, wallLimit: ULong): Instant {
    val seconds = createdAtUnix.toBigInteger() + BigInteger(wallLimit.toString())
    return when {
        seconds > Instant.MAX.epochSecond.toBigInteger() -> Instant.MAX
        seconds < Instant.MIN.epochSecond.toBigInteger() -> Instant.MIN
        else -> Instant.ofEpochSecond(seconds.toLong())
    }
}

private fun workerMillis(maxMillis: Long, deadline: Instant, wallLeft: ULong, at: Instant): Long {
    // The extra second keeps the clamp above the requested duration after subtracting the fractional second.
    val boundedSeconds = wallLeft.coerceAtMost((maxMillis / 1_000 + 2).toULong()).toLong()
    val observedRemaining = Duration.ofSeconds(boundedSeconds).minusNanos(at.nano.toLong())
    val remaining = minOf(Duration.ofMillis(maxMillis), observedRemaining, Duration.between(at, deadline))
    if (remaining < Duration.ofMillis(1)) subagentBudgetDenied("TIME")
    return remaining.toMillis()
}

internal fun subagentBudgetDenied(cause: String): Nothing = throw DstuException(
    DstuError.unavailable("CHAT_BUDGET_$cause", "chat budget does not permit a subagent model call"),
)

private val TOKENS_PER_MILLION = 1_000_000.toBigInteger()
