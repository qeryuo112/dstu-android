package com.deepstudent.features.chat.ui

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationReadback
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.ChatSessionSummary
import com.deepstudent.features.chat.api.ChatVariant
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.services.runtime.api.CapabilityTicket

enum class ChatBlockKind { CONTENT, THINKING, TOOL, UNKNOWN }

data class ChatVisibleBlock(
    val id: String,
    val kind: ChatBlockKind,
    val status: String,
    val text: String?,
    val toolName: String?,
    val toolResult: String?,
    val error: String?,
)

data class ChatVisibleVariant(
    val id: String,
    val modelId: String?,
    val status: String?,
    val error: String?,
    val selectable: Boolean,
    val deletable: Boolean,
    val retryable: Boolean,
)

data class ChatMessageCapabilities(val canRetry: Boolean, val canBranch: Boolean, val canEdit: Boolean, val canBatchRetry: Boolean)

data class ChatVisibleMessage(
    val id: String,
    val role: String,
    val blocks: List<ChatVisibleBlock>,
    val variants: List<ChatVisibleVariant>,
    val activeVariantId: String?,
    val capabilities: ChatMessageCapabilities,
)

data class ChatSessionListState(
    val sessions: List<ChatSessionSummary> = emptyList(),
    val nextCursor: String? = null,
    val collapsed: Boolean = false,
    val loading: Boolean = false,
)

data class ChatConversationState(
    val sessionId: String? = null,
    val revision: String? = null,
    val readOnly: Boolean = false,
    val messages: List<ChatVisibleMessage> = emptyList(),
    val taskId: TaskId? = null,
    val running: Boolean = false,
    val terminal: String? = null,
)

data class ChatComposerState(
    val prompt: String = "",
    val targets: List<ChatModelTarget> = emptyList(),
    val attachments: List<DraftAttachmentReference> = emptyList(),
    val images: Boolean = false,
    val audio: Boolean = false,
    val busy: Boolean = false,
    val editingMessageId: String? = null,
)

data class ChatApprovalState(val tickets: List<CapabilityTicket> = emptyList(), val feedbackCode: String? = null)

data class ChatContributionState(
    val commands: List<ChatComposerCommand> = emptyList(),
    val actions: List<ChatMessageAction> = emptyList(),
    val errorCode: String? = null,
)

data class ChatWorkspaceState(
    val list: ChatSessionListState = ChatSessionListState(),
    val conversation: ChatConversationState = ChatConversationState(),
    val composer: ChatComposerState = ChatComposerState(),
    val approvals: ChatApprovalState = ChatApprovalState(),
    val contributions: ChatContributionState = ChatContributionState(),
    val errorCode: String? = null,
)

/** Pure projection of one stored conversation; it never invents a status or a success. */
object ChatConversationProjection {
    fun readOnly(conversation: ChatConversation): Boolean {
        val session = conversation.session
        val metadata = session.details.metadata as? JsonValue.Object
        return session.mode == "subagent" ||
            metadata?.get("is_subagent") == JsonValue.Bool(true) ||
            session.persistStatus != "active" ||
            session.storage.deletedAt != null
    }

    fun project(conversation: ChatConversation, readOnly: Boolean): List<ChatVisibleMessage> {
        val blocks = conversation.blocks.associateBy(ChatBlock::id)
        return conversation.messages
            .filter { it.storage.deletedAt == null }
            .map { message -> visible(message, blocks, readOnly) }
    }

    fun merge(current: ChatConversation?, readback: ChatGenerationReadback): ChatConversation {
        val base = current ?: ChatConversation(
            ChatSession(readback.sessionId, "general_chat", "", ""),
            emptyList(),
            emptyList(),
        )
        val messages = base.messages.filterNot { it.id == readback.assistant.id } + readback.assistant
        val kept = base.blocks.filterNot { it.messageId == readback.assistant.id }
        return base.copy(messages = messages.sortedBy(ChatMessage::timestamp), blocks = kept + readback.blocks)
    }

    private fun visible(message: ChatMessage, blocks: Map<String, ChatBlock>, readOnly: Boolean): ChatVisibleMessage {
        val variants = message.variantItems().orEmpty()
        val active = variants.firstOrNull { it.id == message.links.activeVariantId }
        val ids = active?.blockIds ?: message.blockIds
        return ChatVisibleMessage(
            id = message.id,
            role = message.role,
            blocks = ids.mapNotNull { blocks[it] }.map(::block),
            variants = variants.map { variant(message, it, variants, readOnly) },
            activeVariantId = message.links.activeVariantId,
            capabilities = ChatMessageCapabilities(
                canRetry = !readOnly && message.role == "assistant",
                canBranch = !readOnly,
                canEdit = !readOnly && message.role == "user",
                canBatchRetry = !readOnly && message.role == "assistant" && variants.isNotEmpty(),
            ),
        )
    }

    private fun variant(message: ChatMessage, variant: ChatVariant, all: List<ChatVariant>, readOnly: Boolean): ChatVisibleVariant {
        val status = variant.status
        return ChatVisibleVariant(
            id = variant.id.orEmpty(),
            modelId = variant.modelId,
            status = status,
            error = variant.error,
            selectable = !readOnly && status != "error",
            deletable = !readOnly && all.size > 1 && status != "streaming",
            retryable = !readOnly && (status == "cancelled" || status == "error"),
        )
    }

    private fun block(block: ChatBlock): ChatVisibleBlock = ChatVisibleBlock(
        id = block.id,
        kind = when (block.type) {
            "content" -> ChatBlockKind.CONTENT
            "thinking" -> ChatBlockKind.THINKING
            "mcp_tool" -> ChatBlockKind.TOOL
            else -> ChatBlockKind.UNKNOWN
        },
        status = block.status,
        text = block.details.content,
        toolName = block.details.toolName,
        toolResult = block.details.toolOutput?.literal(),
        error = block.details.error,
    )
}
