package com.deepstudent.app.runtime

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatRepository
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderCancellation
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamResult
import com.deepstudent.services.providers.api.ProviderTool
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.Base64
import java.util.UUID

internal class MainProviderTurn(
    val selection: ProviderSelection,
    val sessionId: String,
    val user: ProviderMessage,
    val tools: List<ProviderTool> = emptyList(),
    val context: MainTurnContext = MainTurnContext(),
    val attachments: com.deepstudent.features.chat.api.ChatAttachmentOptions? = null,
    val confirmation: com.deepstudent.features.chat.api.ChatModelConfirmation? = null,
) {
    init {
        require(sessionId.isNotBlank() && user.role == ProviderRole.USER)
    }
}

/** Uses the existing conversation transaction; provider-private state is never sent to a visible event sink. */
internal class MainProviderConversations(
    private val repository: ChatRepository,
    private val config: ProviderConfigService,
    private val access: ProviderCallAccess,
    private val context: MainCompiledChatContext,
    private val attachments: MainChatAttachments? = null,
    private val modelPolicy: MainChatModelPolicy? = null,
) {
    private val writes = Array(16) { Mutex() }

    suspend fun call(
        turn: MainProviderTurn,
        cancellation: ProviderCancellation = ProviderCancellation { false },
        events: ProviderEventSink = ProviderEventSink {},
    ): ProviderResult<ProviderStreamResult> = writes[(turn.sessionId.hashCode() and Int.MAX_VALUE) % writes.size].withLock {
        if (cancellation.isCancelled()) return@withLock ProviderResult.Cancelled
        val model = when (val result = resolveModel(turn)) {
            is ProviderResult.Success -> result.value
            is ProviderResult.Failure -> return@withLock result
            ProviderResult.Cancelled -> return@withLock ProviderResult.Cancelled
        }
        executeTurn(turn, model, cancellation, events)
    }

    private suspend fun executeTurn(
        turn: MainProviderTurn,
        model: MainChatModel?,
        cancellation: ProviderCancellation,
        events: ProviderEventSink,
    ): ProviderResult<ProviderStreamResult> {
        val messageId = "msg_${UUID.randomUUID()}"
        val selected = turn.withSelection(model?.selection ?: turn.selection)
        val prepared = when (val preparation = tryPrepareAttachments(selected, messageId)) {
            is ProviderResult.Success -> preparation.value
            is ProviderResult.Failure -> return preparation
            ProviderResult.Cancelled -> return ProviderResult.Cancelled
        }
        val composed = prepared?.let { selected.withAttachmentContext(it) } ?: selected
        val compiled = context.compile(composed, messageId, model = model, media = prepared?.media)
        if (cancellation.isCancelled()) return ProviderResult.Cancelled
        if (!compiled.fits) return ProviderResult.Failure(ProviderFailure(ProviderFailureCode.CONTEXT_WINDOW_EXCEEDED))
        return streamCompiled(selected, messageId, compiled, prepared, cancellation, events)
    }

    private suspend fun streamCompiled(
        turn: MainProviderTurn,
        messageId: String,
        compiled: MainCompiledTurn,
        prepared: PreparedChatAttachments?,
        cancellation: ProviderCancellation,
        events: ProviderEventSink,
    ): ProviderResult<ProviderStreamResult> {
        val history = MainProviderReplyHistory()
        val capture = MainAssistantBlockCapture(messageId, 1L)
        val observed = blockObserver(capture, events)
        val result = config.call(
            turn.selection,
            compiled.messages(prepared?.media),
            turn.tools,
            turn.sessionId,
            cancellation,
            access,
            ProviderEventSink { event -> history.consume(event, observed) },
        )
        if (result !is ProviderResult.Success) return result
        if (cancellation.isCancelled()) return ProviderResult.Cancelled
        val terminal = ProviderStreamEvent.Completed(result.value.stopReason, result.value.usage)
        // A terminal tool declaration is still reported, but never persisted as a completed round.
        if (terminal.stopReason == ProviderStopReason.STOP) {
            capture.accept(terminal)
            val metadata = history.metadata(result.value.nativeHistory)
            val saved = completedConversation(turn, compiled.existing, messageId, capture.completedBlocks(), metadata)
            saveCompleted(saved, prepared)
        }
        events.emit(terminal)
        return result
    }

    private suspend fun saveCompleted(conversation: ChatConversation, prepared: PreparedChatAttachments?) {
        if (prepared == null) {
            repository.save(conversation)
        } else {
            repository.saveWithAttachments(conversation, conversation.messages.first().id, prepared.records)
        }
    }

    private suspend fun tryPrepareAttachments(turn: MainProviderTurn, messageId: String): ProviderResult<PreparedChatAttachments?> = try {
        ProviderResult.Success(prepareAttachments(turn, messageId))
    } catch (failure: com.deepstudent.services.providers.api.ProviderException) {
        ProviderResult.Failure(failure.failure)
    } catch (_: com.deepstudent.core.common.error.DstuException) {
        ProviderResult.Failure(ProviderFailure(ProviderFailureCode.ATTACHMENT_UNSUPPORTED))
    }

    private suspend fun prepareAttachments(turn: MainProviderTurn, messageId: String): PreparedChatAttachments? {
        val options = turn.attachments?.takeIf { it.references.isNotEmpty() } ?: return null
        val target = when (val resolved = config.resolve(turn.selection)) {
            is ProviderResult.Success -> resolved.value
            is ProviderResult.Failure -> throw com.deepstudent.services.providers.api.ProviderException(resolved.failure)
            ProviderResult.Cancelled -> throw kotlinx.coroutines.CancellationException("attachment route selection cancelled")
        }
        return checkNotNull(attachments).prepare(options, target, com.deepstudent.core.common.id.TaskId.parse(messageId))
    }

    private fun resolveModel(turn: MainProviderTurn): ProviderResult<MainChatModel?> =
        modelPolicy?.resolve(turn.selection, turn.confirmation, turn.attachments) ?: ProviderResult.Success(null)

    private fun MainProviderTurn.withSelection(value: ProviderSelection): MainProviderTurn = MainProviderTurn(
        value,
        sessionId,
        user,
        tools,
        context,
        attachments,
        confirmation,
    )

    private fun MainProviderTurn.withAttachmentContext(prepared: PreparedChatAttachments): MainProviderTurn = MainProviderTurn(
        selection,
        sessionId,
        user,
        tools,
        context.copy(references = context.references + prepared.text),
        attachments,
        confirmation,
    )
}

/** The capture observes the visible stream; usage frames carry no blocks and are ignored by it. */
private fun blockObserver(capture: MainAssistantBlockCapture, visible: ProviderEventSink) = ProviderEventSink { event ->
    capture.accept(event)
    visible.emit(event)
}

/** One save writes the user row and the assistant's ordered content/thinking blocks; ids stay consistent. */
private fun completedConversation(
    turn: MainProviderTurn,
    existing: ChatConversation?,
    messageId: String,
    blocks: List<ChatBlock>,
    metadata: JsonValue.Object?,
): ChatConversation {
    val now = Instant.now()
    val session = existing?.session?.copy(updatedAt = now.toString())
        ?: ChatSession(turn.sessionId, "general_chat", now.toString(), now.toString())
    val previousTimestamp = existing?.messages?.maxOfOrNull { it.timestamp } ?: 0L
    val timestamp = maxOf(now.toEpochMilli(), previousTimestamp + 1)
    val attachments = turn.user.nativeContent?.imageDataUrls.orEmpty()
    val user = conversationMessage(session.id, ProviderRole.USER, turn.user.text, timestamp, userPayload(attachments))
    // No block is invented for an empty assistant reply; blockIds mirror the block rows exactly.
    val assistant = ChatMessage(
        messageId,
        session.id,
        ProviderRole.ASSISTANT.wireName,
        blocks.map(ChatBlock::id),
        timestamp + 1,
        payload = MessagePayload(metadata = metadata),
    )
    return ChatConversation(session, listOf(user.first, assistant), listOf(user.second) + blocks)
}

private fun userPayload(images: List<String>): MessagePayload {
    val attachments = images.mapNotNull(::inlineAttachment)
    return MessagePayload(attachments = attachments.takeIf { it.isNotEmpty() }?.let(JsonValue::array))
}

private fun inlineAttachment(url: String): JsonValue.Object? {
    val meta = url.substringBefore(',')
    if (!meta.startsWith("data:image/") || !meta.endsWith(";base64")) return null
    val mime = meta.removePrefix("data:").removeSuffix(";base64")
    val bytes = runCatching { Base64.getDecoder().decode(url.substringAfter(',', "")) }.getOrNull() ?: return null
    if (bytes.isEmpty()) return null
    return JsonValue.Object.Builder().put("id", "att_${UUID.randomUUID()}").put("type", "image")
        .put("name", "image").put("mimeType", mime).put("size", bytes.size).put("status", "ready").put("previewUrl", url).build()
}

private fun conversationMessage(
    sessionId: String,
    role: ProviderRole,
    text: String,
    timestamp: Long,
    payload: MessagePayload,
): Pair<ChatMessage, ChatBlock> {
    val messageId = "msg_${UUID.randomUUID()}"
    val blockId = "blk_${UUID.randomUUID()}"
    val row = ChatMessage(messageId, sessionId, role.wireName, listOf(blockId), timestamp, payload = payload)
    return row to ChatBlock(blockId, messageId, "content", "success", 0, BlockDetails(content = text))
}
