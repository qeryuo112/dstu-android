package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.RustText
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.chatInvalidOperation
import com.deepstudent.features.chat.api.chatMissingMessage

class ChatRewindPlan(
    val user: ChatMessage,
    val prompt: String,
    val removedMessageIds: List<String>,
    val editedBlock: ChatBlock? = null,
    val reusedAssistantId: String? = null,
) {
    override fun toString(): String = "ChatRewindPlan(redacted)"
}

object ChatHistoryRewind {
    fun edit(history: ChatConversation, messageId: String, newContent: String, replaceReferences: Boolean = false): ChatRewindPlan {
        validatePrompt(newContent)
        val (at, message) = history.ownedMessage(messageId, "user")
        val block = history.userBlocks(message).firstOrNull() ?: missingContent()
        val edited = block.copy(
            details = block.details.copy(content = newContent),
            storage = block.storage.copy(llmContent = null),
        )
        val metadata = message.payload.metadata as? JsonValue.Object
        val stale = if (replaceReferences) STALE_EDIT_METADATA + "contextSnapshot" else STALE_EDIT_METADATA
        val updated = message.copy(
            payload = message.payload.copy(
                metadata = metadata?.let { JsonValue.Object.from(it.asMap() - stale) } ?: message.payload.metadata,
            ),
        )
        return ChatRewindPlan(updated, newContent, history.messages.drop(at + 1).map(ChatMessage::id), edited)
    }

    fun retry(history: ChatConversation, messageId: String): ChatRewindPlan {
        val (at, message) = history.ownedMessage(messageId, "assistant")
        val user = sourceUser(history, at)
        return ChatRewindPlan(user, prompt(history, user), history.messages.drop(at).map(ChatMessage::id), reusedAssistantId = message.id)
    }

    fun previousUser(history: ChatConversation, assistantId: String): ChatMessage {
        val (at, _) = history.ownedMessage(assistantId, "assistant")
        return sourceUser(history, at)
    }

    fun prompt(history: ChatConversation, user: ChatMessage): String =
        history.userBlocks(user).joinToString("") { it.details.content.orEmpty() }.also(::validatePrompt)

    private fun sourceUser(history: ChatConversation, at: Int): ChatMessage = history.messages.subList(0, at)
        .lastOrNull { it.role == "user" && it.storage.deletedAt == null }
        ?: chatInvalidOperation("CHAT_NO_SOURCE_USER", "no preceding chat user message")

    private fun ChatConversation.ownedMessage(messageId: String, role: String): Pair<Int, ChatMessage> {
        val at = messages.indexOfFirst { it.id == messageId && it.sessionId == session.id && it.storage.deletedAt == null }
        if (at < 0) chatMissingMessage()
        val target = messages[at]
        if (target.role != role) chatInvalidOperation("CHAT_WRONG_MESSAGE_ROLE", "invalid chat message role for this operation")
        return at to target
    }

    private fun ChatConversation.userBlocks(user: ChatMessage) =
        blocks.filter { it.messageId == user.id && it.type == "content" && it.storage.deletedAt == null }.sortedBy { it.blockIndex }

    fun validatePrompt(content: String) {
        if (content.length > 32_768 || RustText.trim(content).isEmpty()) missingContent()
    }

    private fun missingContent(): Nothing = chatInvalidOperation("CHAT_INVALID_CONTENT", "chat content is missing or exceeds its limit")

    private val STALE_EDIT_METADATA = setOf("canonicalContent", "executionSnapshot")
}
