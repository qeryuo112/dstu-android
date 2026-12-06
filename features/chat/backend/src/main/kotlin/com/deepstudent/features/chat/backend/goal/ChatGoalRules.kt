package com.deepstudent.features.chat.backend.goal

import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.ChatHistoryRewind
import java.nio.charset.StandardCharsets

object ChatGoalRules {
    const val MAX_CONTINUATIONS = 20L

    fun objective(value: String): String {
        ChatHistoryRewind.validatePrompt(value)
        require('\u0000' !in value && StandardCharsets.UTF_8.newEncoder().canEncode(value)) { "invalid goal objective encoding" }
        return value.trim()
    }

    fun budget(value: Long?) {
        require(value == null || value > 0) { "goal budget must be positive" }
    }

    fun exhausted(goal: ChatGoal): Boolean = goal.accounting.let {
        it.continuationCount >= MAX_CONTINUATIONS || it.tokenBudget?.let { limit -> it.tokensUsed >= limit } == true
    }

    val pausable = setOf(ChatGoalStatus.ACTIVE, ChatGoalStatus.WAITING_USER)
    val resumable = setOf(ChatGoalStatus.PAUSED, ChatGoalStatus.BLOCKED, ChatGoalStatus.USAGE_LIMITED, ChatGoalStatus.BUDGET_LIMITED)
    val modelStatuses = setOf(ChatGoalStatus.COMPLETE, ChatGoalStatus.BLOCKED, ChatGoalStatus.WAITING_USER)
}
