package com.deepstudent.features.chat.backend.goal

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.services.providers.api.ProviderException
import com.deepstudent.services.providers.api.ProviderFailureCode

object ChatGoalFailures {
    fun stop(failure: Exception): ChatGoalStatus? = when {
        failure is ProviderException && failure.failure.code == ProviderFailureCode.RATE_LIMITED -> ChatGoalStatus.USAGE_LIMITED
        failure is DstuException && failure.error.code in USAGE_CODES -> ChatGoalStatus.USAGE_LIMITED
        else -> null
    }

    fun beforeAdmission(failure: Exception): ChatGoalStatus? = stop(failure) ?: when {
        failure is ProviderException -> ChatGoalStatus.BLOCKED
        failure is DstuException && failure.error.code in setOf("CHAT_READ_ONLY", "CHAT_NOT_ACTIVE") -> ChatGoalStatus.BLOCKED
        else -> null
    }

    private val USAGE_CODES = setOf(
        "CHAT_BUDGET_USAGE_MISSING",
        "CHAT_BUDGET_ROUNDS",
        "CHAT_BUDGET_TIME",
        "CHAT_BUDGET_TOKENS",
        "CHAT_BUDGET_COST",
        "CHAT_BUDGET_UNKNOWN_COST",
        "CHAT_BUDGET_TOOL_CALLS",
    )
}
