package com.deepstudent.features.chat.api.goal

/** Local runtime state; never grants execution authority to another device. */
enum class ChatGoalStatus(val wire: String) {
    ACTIVE("active"),
    PAUSED("paused"),
    BLOCKED("blocked"),
    USAGE_LIMITED("usage_limited"),
    BUDGET_LIMITED("budget_limited"),
    COMPLETE("complete"),
    WAITING_USER("waiting_user"),
}

data class ChatGoalAccounting(
    val tokenBudget: Long?,
    val tokensUsed: Long = 0,
    val timeUsedSeconds: Long = 0,
    val continuationCount: Long = 0,
) {
    init {
        require(tokenBudget == null || tokenBudget > 0) { "goal budget must be positive" }
        require(tokensUsed >= 0 && timeUsedSeconds >= 0 && continuationCount >= 0) { "invalid goal accounting" }
    }

    val remainingTokens: Long? get() = tokenBudget?.let { if (tokensUsed >= it) 0L else it - tokensUsed }
}

data class ChatGoal(
    val sessionId: String,
    val goalId: String,
    val objective: String,
    val status: ChatGoalStatus,
    val accounting: ChatGoalAccounting,
    val createdAtMillis: Long,
    val revision: Long,
) {
    override fun toString(): String = "ChatGoal(sessionId=$sessionId, goalId=$goalId, status=$status, redacted)"
}
