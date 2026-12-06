package com.deepstudent.features.chat.api.goal

import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.services.runtime.api.TaskHandle
import kotlinx.coroutines.flow.Flow

interface ChatGoalOperations {
    suspend fun get(sessionId: String): ChatGoal?
    fun observe(sessionId: String): Flow<ChatGoal?>
    suspend fun create(sessionId: String, objective: String, tokenBudget: Long?, model: ChatGenerationModel): ChatGoal
    suspend fun edit(sessionId: String, goalId: String, revision: Long, objective: String, tokenBudget: Long?): ChatGoal
    suspend fun pause(sessionId: String, goalId: String, revision: Long): ChatGoal
    suspend fun resume(sessionId: String, goalId: String, revision: Long, model: ChatGenerationModel): ChatGoal
    suspend fun clear(sessionId: String, goalId: String, revision: Long)
    suspend fun submit(request: ChatGenerationRequest, allowedTokenBudget: Long?): TaskHandle
}
