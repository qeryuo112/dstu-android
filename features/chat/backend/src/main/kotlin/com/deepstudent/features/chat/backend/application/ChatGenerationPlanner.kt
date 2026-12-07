package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatCompactionReceipt
import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatTurnIds
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.features.chat.api.chatConflict
import com.deepstudent.features.chat.api.chatInvalidOperation
import com.deepstudent.features.chat.api.chatMissingMessage
import java.time.Instant
import java.util.UUID

class ChatGenerationSource(val history: ChatContextHistory?, val revision: String)

class ChatGenerationPlan(
    val request: ChatGenerationRequest,
    val attempt: ChatGenerationAttempt,
    val input: ChatGenerationInput,
    val response: ChatGenerationResponse,
    val goal: com.deepstudent.features.chat.backend.goal.ChatGoalTurn? = null,
) {
    val user: ChatMessage get() = input.user
    val prompt: String get() = input.prompt
    val editedBlock: ChatBlock? get() = input.rewind?.editedBlock
    val history: ChatContextHistory? get() = input.history
    val removedIds: List<String> get() = input.rewind?.removedMessageIds.orEmpty()
    val assistantId: String get() = response.id
    val slots: List<ChatGenerationSlot> get() = response.slots
    val variantResponse: Boolean get() = response.variantResponse
    internal fun afterCompaction(receipt: ChatCompactionReceipt): ChatGenerationPlan {
        val next = receipt.history
        check(request.intent is ChatGenerationIntent.Send && planMatches(receipt)) { "compaction does not belong to this turn" }
        val revision = checkNotNull(next.revision)
        return ChatGenerationPlan(
            request,
            ChatGenerationAttempt(attempt.taskId, attempt.generation, revision, attempt.startedAt),
            ChatGenerationInput(user, prompt, next, input.rewind),
            response,
            goal,
        )
    }

    private fun planMatches(receipt: ChatCompactionReceipt): Boolean =
        history?.revision == attempt.revision && receipt.beforeRevision == attempt.revision &&
            receipt.history.turn.conversation.session.id == request.sessionId

    override fun toString(): String = "ChatGenerationPlan(redacted)"
}

class ChatGenerationAttempt(val taskId: TaskId, val generation: Long, val revision: String, val startedAt: Instant)

class ChatGenerationInput(val user: ChatMessage, val prompt: String, val history: ChatContextHistory?, val rewind: ChatRewindPlan? = null)

class ChatGenerationResponse(val id: String, val slots: List<ChatGenerationSlot>, val variantResponse: Boolean)

class ChatGenerationSlot(val id: String, val model: ChatGenerationModel, val index: Int)

object ChatGenerationPlanner {
    fun plan(
        source: ChatGenerationSource,
        request: ChatGenerationRequest,
        taskId: TaskId,
        generation: Long,
        at: Instant,
        goal: com.deepstudent.features.chat.backend.goal.ChatGoalTurn? = null,
    ): ChatGenerationPlan {
        val expected = request.revision
        if (expected != null &&
            expected != source.revision
        ) {
            chatConflict("CHAT_HISTORY_CONFLICT", "chat history changed; reload and try again")
        }
        val turnIds = ChatTurnIds.of(taskId, generation)
        val input = input(source.history, request, turnIds.userId, at)
        val intent = request.intent
        val assistantId = when (intent) {
            is ChatGenerationIntent.RetryVariants -> intent.messageId
            else -> input.rewind?.reusedAssistantId ?: turnIds.assistantId
        }
        val slots = request.models.mapIndexed { index, model ->
            ChatGenerationSlot(model.retryVariantId ?: "var_${stableId(taskId, generation, "variant:$index")}", model, index)
        }
        val variant = slots.size > 1 || intent is ChatGenerationIntent.RetryVariants
        return ChatGenerationPlan(
            request,
            ChatGenerationAttempt(taskId, generation, source.revision, at),
            input,
            ChatGenerationResponse(assistantId, slots, variant),
            goal,
        )
    }

    private fun input(history: ChatContextHistory?, request: ChatGenerationRequest, userId: String, at: Instant): ChatGenerationInput {
        val intent = request.intent
        if (intent is ChatGenerationIntent.Send) {
            ChatHistoryRewind.validatePrompt(intent.content)
            val time = maxOf(at.toEpochMilli(), (history?.turn?.conversation?.messages?.lastOrNull()?.timestamp ?: 0L) + 1)
            return ChatGenerationInput(ChatMessage(userId, request.sessionId, "user", emptyList(), time), intent.content, history)
        }
        val captured = history ?: chatInvalidOperation("CHAT_SESSION_NOT_FOUND", "chat session not found")
        val chat = captured.turn.conversation
        return when (intent) {
            is ChatGenerationIntent.Edit -> rewind(
                captured,
                ChatHistoryRewind.edit(chat, intent.messageId, intent.content, replaceReferences = request.attachments != null),
                intent.messageId,
            )

            is ChatGenerationIntent.RetryMessage -> rewind(captured, ChatHistoryRewind.retry(chat, intent.messageId), intent.messageId)

            is ChatGenerationIntent.RetryVariants -> {
                verifyVariantRetry(chat, intent, request.models)
                val user = ChatHistoryRewind.previousUser(chat, intent.messageId)
                ChatGenerationInput(user, ChatHistoryRewind.prompt(chat, user), captured)
            }

            else -> error("unexpected generation intent")
        }
    }

    private fun rewind(history: ChatContextHistory, plan: ChatRewindPlan, target: String): ChatGenerationInput {
        val chat = history.turn.conversation
        val removed = plan.removedMessageIds.toHashSet()
        val messages = chat.messages.filterNot { it.id in removed }.map { if (it.id == plan.user.id) plan.user else it }
        val blocks = chat.blocks.filterNot { it.messageId in removed }.map { if (it.id == plan.editedBlock?.id) plan.editedBlock else it }
        val compaction = history.compaction?.takeIf { record ->
            val boundary = if (record.summaryMessageId == record.tailStartMessageId) record.rangeEndMessageId else record.tailStartMessageId
            val boundaryIndex = chat.messages.indexOfFirst { it.id == boundary && it.storage.deletedAt == null }
            record.summaryMessageId !in removed && boundaryIndex >= 0 && chat.messages.indexOfFirst { it.id == target } > boundaryIndex
        }
        return ChatGenerationInput(
            plan.user,
            plan.prompt,
            history.copy(
                turn = TurnSnapshot.freeze(chat.copy(messages = messages, blocks = blocks)),
                compaction = compaction,
                revision = null,
            ),
            plan,
        )
    }

    private fun verifyVariantRetry(chat: ChatConversation, intent: ChatGenerationIntent.RetryVariants, models: List<ChatGenerationModel>) {
        val row = chat.messages.firstOrNull { it.id == intent.messageId && it.storage.deletedAt == null } ?: chatMissingMessage()
        if (row.role != "assistant") chatInvalidOperation("CHAT_WRONG_MESSAGE_ROLE", "only assistant variants can be retried")
        val allowed = if (intent.batch) setOf("success", "cancelled", "error") else setOf("cancelled", "error")
        for (model in models) {
            val variant = ChatVariantChanges.find(row, checkNotNull(model.retryVariantId))
            if (variant.status !in
                allowed
            ) {
                chatInvalidOperation("CHAT_VARIANT_CANNOT_RETRY", "variant cannot be retried in its current state")
            }
        }
    }
}

internal fun stableId(taskId: TaskId, generation: Long, purpose: String): UUID =
    UUID.nameUUIDFromBytes("${taskId.value}:$generation:$purpose".encodeToByteArray())
