package com.deepstudent.app.runtime

import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatTurnBlockKind
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.backend.application.AssistantAcceptance
import com.deepstudent.features.chat.backend.application.AssistantBlockReducer
import com.deepstudent.features.chat.backend.application.AssistantTurnPhase
import com.deepstudent.features.chat.backend.application.AssistantTurnSnapshot
import com.deepstudent.features.chat.backend.application.toAssistantStreamEvent
import com.deepstudent.features.chat.backend.application.visibleBlocks
import com.deepstudent.services.providers.api.ProviderStreamEvent

/** Translates provider events without copying private history or tool results into shared chat rows. */
internal class MainAssistantBlockCapture(private val messageId: String, generation: Long, logger: Logger = NoopLogger) {
    private val reducer = AssistantBlockReducer(messageId, generation, logger = logger)
    private var sequence = 0L

    fun accept(event: ProviderStreamEvent) {
        val normalized = when (event) {
            is ProviderStreamEvent.Completed -> ChatTurnEvent.Completed
            else -> event.toChatBlockEvent()
        }?.toAssistantStreamEvent() ?: return
        val result = reducer.accept(sequence++, normalized)
        check(result is AssistantAcceptance.Applied) { "assistant stream rejected a local sequence" }
    }

    fun snapshot(): AssistantTurnSnapshot = reducer.snapshot()

    /** Shared blocks expose only committed text and thinking. Tool declarations are not results. */
    fun completedBlocks(): List<ChatBlock> {
        val snapshot = reducer.snapshot()
        check(snapshot.phase == AssistantTurnPhase.COMPLETED) { "assistant stream is not complete" }
        return snapshot.visibleBlocks().mapIndexed { order, block ->
            val type = when (block.kind) {
                ChatTurnBlockKind.CONTENT -> "content"
                ChatTurnBlockKind.THINKING -> "thinking"
            }
            ChatBlock(block.id, messageId, type, "success", order.toLong(), BlockDetails(content = block.text))
        }
    }
}

/** The only application projection from provider frames to turn block events; both entries reuse it. */
internal fun ProviderStreamEvent.toChatBlockEvent(): ChatTurnEvent? = when (this) {
    is ProviderStreamEvent.TextDelta -> ChatTurnEvent.Text(text)

    is ProviderStreamEvent.ReasoningDelta -> ChatTurnEvent.Reasoning(text)

    is ProviderStreamEvent.ToolCallDelta -> ChatTurnEvent.ToolDelta(
        index = index,
        toolCallId = id,
        name = name,
        argumentsFragment = argumentsFragment,
        argumentsComplete = argumentsComplete,
    )

    is ProviderStreamEvent.UsageReported, is ProviderStreamEvent.ResponsesMetadata, is ProviderStreamEvent.Completed -> null
}
