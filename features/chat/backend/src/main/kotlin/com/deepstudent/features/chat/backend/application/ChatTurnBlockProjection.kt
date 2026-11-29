package com.deepstudent.features.chat.backend.application

import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnBlockKind
import com.deepstudent.features.chat.api.ChatTurnEvent

fun ChatTurnEvent.toAssistantStreamEvent(): AssistantStreamEvent? = when (this) {
    is ChatTurnEvent.Text -> AssistantStreamEvent.Text(delta)

    is ChatTurnEvent.Reasoning -> AssistantStreamEvent.Reasoning(delta)

    is ChatTurnEvent.ToolDelta -> AssistantStreamEvent.ToolDelta(
        index = index,
        toolCallId = toolCallId,
        name = name,
        argumentsFragment = argumentsFragment.takeUnless { argumentsComplete },
        argumentsSnapshot = argumentsFragment.takeIf { argumentsComplete },
        complete = argumentsComplete,
    )

    is ChatTurnEvent.Usage, is ChatTurnEvent.CompiledInputEstimate, is ChatTurnEvent.PreparedAttachments -> null

    ChatTurnEvent.Completed -> AssistantStreamEvent.Completed
}

/** The runtime's first visible block keeps the pre-existing turn anchor, even when it is thinking. */
fun AssistantTurnSnapshot.visibleBlocks(firstBlockId: String? = null): List<ChatTurnBlock> = buildList {
    for (block in blocks) {
        val kind = when (block.kind) {
            AssistantBlockKind.CONTENT -> ChatTurnBlockKind.CONTENT
            AssistantBlockKind.THINKING -> ChatTurnBlockKind.THINKING
            AssistantBlockKind.TOOL -> continue
        }
        val id = if (isEmpty()) firstBlockId ?: block.blockId else block.blockId
        add(ChatTurnBlock(id, kind, block.text))
    }
}

internal fun List<ChatTurnBlock>.replyText(): String = joinToString(separator = "") {
    if (it.kind == ChatTurnBlockKind.CONTENT) it.text else ""
}
