package com.deepstudent.features.chat.backend.goal

import com.deepstudent.features.chat.api.goal.ChatGoal

class ChatGoalTurn(val goal: ChatGoal?, val wake: Boolean, val creation: ChatGoalCreation? = null) {
    init {
        require(!wake || goal != null) { "goal wake requires a captured goal" }
    }

    override fun toString(): String = "ChatGoalTurn(redacted)"
}

class ChatGoalCreation(val allowedTokenBudget: Long?) {
    init {
        ChatGoalRules.budget(allowedTokenBudget)
    }
}
