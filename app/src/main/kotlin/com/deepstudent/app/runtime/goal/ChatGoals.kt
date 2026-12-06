package com.deepstudent.app.runtime.goal

import com.deepstudent.app.DstuApplication
import com.deepstudent.features.chat.api.goal.ChatGoalOperations

internal suspend fun DstuApplication.chatGoals(): ChatGoalOperations = runtime().let {
    it.conversation.goalPorts(it.controller, it.scope)
}
