package com.deepstudent.features.chat.backend.application

import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import java.time.Instant

data class ChatSubagentAllowanceRequest(val maxTokens: ULong, val maxWorkerMillis: Long) {
    init {
        require(maxTokens > 0uL) { "invalid subagent token quota" }
        require(maxWorkerMillis in 1..SubagentLimits.MAX_WORKER_MILLIS) { "invalid subagent wall-time request" }
    }
}

data class ChatSubagentAllowance(val budget: ChatRunBudget, val deadline: Instant, val workerMillis: Long, val tokens: ULong)
