package com.deepstudent.features.chat.backend.goal

import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.services.runtime.api.TaskHandle

fun interface ChatGoalSubmissions {
    suspend fun submit(request: ChatGenerationRequest, enqueue: suspend (ChatGoalTurn?) -> TaskHandle): TaskHandle
}
