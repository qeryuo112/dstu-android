package com.deepstudent.features.chat.api

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException

class ChatHistoryView(val conversation: ChatConversation, val revision: String) {
    override fun toString(): String = "ChatHistoryView(redacted)"
}

data class ChatMessageTarget(val sessionId: String, val messageId: String, val revision: String) {
    init {
        require(sessionId.isNotBlank() && messageId.isNotBlank()) { "missing chat target" }
        require(revision.matches(Regex("[0-9a-f]{64}"))) { "invalid chat history revision" }
    }
}

data class ChatBranchIds(
    val messages: Map<String, String>,
    val blocks: Map<String, String>,
    val variants: Map<String, String>,
    val attachments: Map<String, String> = emptyMap(),
)

data class ChatBranchResult(val sessionId: String, val ids: ChatBranchIds)

data class ChatVariantDeletion(val deletedVariantId: String, val remainingCount: Int, val activeVariantId: String?)

class ChatConversationPorts(val history: ChatConversationOperations, val generation: ChatGenerationOperations)

interface ChatConversationOperations {
    suspend fun snapshot(sessionId: String): ChatHistoryView?
    suspend fun branch(target: ChatMessageTarget): ChatBranchResult
    suspend fun selectVariant(target: ChatMessageTarget, variantId: String)
    suspend fun deleteVariant(target: ChatMessageTarget, variantId: String): ChatVariantDeletion
}

fun chatMissingMessage(): Nothing = throw DstuException(DstuError.validation("CHAT_MESSAGE_NOT_FOUND", "chat message not found"))

fun chatInvalidOperation(code: String, description: String): Nothing = throw DstuException(DstuError.validation(code, description))

fun chatConflict(code: String, description: String): Nothing = throw DstuException(DstuError.conflict(code, description))
