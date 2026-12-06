package com.deepstudent.features.chat.backend.goal

import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import java.time.Instant

class ChatGoalRejection(
    val task: RuntimeTaskGeneration,
    val sessionId: String,
    val turn: ChatGoalTurn,
    val status: ChatGoalStatus,
    val at: Instant,
) {
    init {
        require(turn.wake) { "only a trusted goal wake may be rejected" }
        require(status in setOf(ChatGoalStatus.PAUSED, ChatGoalStatus.BLOCKED, ChatGoalStatus.USAGE_LIMITED)) {
            "invalid goal preflight outcome"
        }
    }

    override fun toString(): String = "ChatGoalRejection(redacted)"
}
