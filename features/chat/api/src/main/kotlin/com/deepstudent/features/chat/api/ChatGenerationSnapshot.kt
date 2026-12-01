package com.deepstudent.features.chat.api

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.services.runtime.api.RuntimeState

class ChatGenerationSnapshot(val taskId: TaskId, val state: RuntimeState, val response: ChatGenerationReadback?) {
    override fun toString(): String = "ChatGenerationSnapshot(taskId=$taskId,state=$state)"
}

class ChatGenerationReadback(val sessionId: String, val assistant: ChatMessage, val blocks: List<ChatBlock>) {
    override fun toString(): String = "ChatGenerationReadback(redacted)"
}
