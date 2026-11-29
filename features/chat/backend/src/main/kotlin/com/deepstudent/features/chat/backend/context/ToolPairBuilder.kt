package com.deepstudent.features.chat.backend.context

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatMessage

/**
 * history-replay.ts tool round building — call/result pairs keep their
 * original IDs and stay ordered (S3.12 slice of HistoryProjection).
 */
object ToolPairBuilder {

    /** Caller-supplied replay metadata (desktop BlockReplayData + persisted meta views). */
    data class ReplayMeta(
        /** blockId → replayed LLM content override (user messages, empty = no override). */
        val llmContentByBlock: Map<String, String> = emptyMap(),
        /** blockId → original toolCallId (blank falls back to `tc_` + block id tail). */
        val toolCallIdByBlock: Map<String, String> = emptyMap(),
        /** blockId → round text for the assistant call message. */
        val roundTextByBlock: Map<String, String> = emptyMap(),
        /** callId → reasoning/signature replayed with the call. */
        val reasoningByCall: Map<String, Reasoning> = emptyMap(),
    ) {
        data class Reasoning(val thinking: String?, val signature: String?)
    }

    data class ToolPair(val call: LegacyChatMessage, val result: LegacyChatMessage)

    /** Tool block view consumed by the pair builder. */
    data class ToolBlock(
        val blockId: String,
        val toolName: String?,
        val toolInput: JsonValue,
        val toolOutput: JsonValue,
        val status: String,
        val error: String?,
        val storedCallId: String? = null,
        val storedRoundText: String? = null,
    )

    fun buildToolPair(block: ToolBlock, replay: ReplayMeta, entryThinking: String?): ToolPair {
        val id = resolvedCallId(block, replay)
        val reasoning = replay.reasoningByCall[id]
        val success = block.status == "success"
        val roundText = replay.roundTextByBlock[block.blockId] ?: block.storedRoundText.orEmpty()
        val call = makeEmptyMessage("assistant", roundText).copy(
            header = MessageHeader(
                thinkingContent = reasoning?.thinking ?: entryThinking,
                thoughtSignature = reasoning?.signature,
            ),
            toolCall = LegacyToolCall(id, block.toolName.orEmpty(), block.toolInput),
        )
        val result = makeEmptyMessage("tool", resultContent(block, success)).copy(
            toolResult = LegacyToolResult(
                callId = id,
                ok = success,
                error = block.error,
                dataJson = block.toolOutput,
            ),
        )
        return ToolPair(call, result)
    }

    private fun resolvedCallId(block: ToolBlock, replay: ReplayMeta): String {
        val stored = replay.toolCallIdByBlock[block.blockId] ?: block.storedCallId
        return stored?.takeIf(String::isNotBlank) ?: "tc_${block.blockId.removePrefix("blk_")}"
    }

    /** Desktop content shaping: success is the opaque literal, failure is the error text. */
    private fun resultContent(block: ToolBlock, success: Boolean): String {
        if (!success && !block.error.isNullOrEmpty()) return "Error: ${block.error}"
        return (block.toolOutput as? JsonValue.Text)?.value ?: block.toolOutput.literal()
    }

    /** history-replay.ts isToolCallBlock — block types that carry a tool call. */
    val TOOL_CALL_BLOCK_TYPES = setOf(
        "mcp_tool", "ask_user", "memory", "web_search", "graph", "rag",
        "insight_recall", "academic_search", "sleep", "subagent_embed", "workbench_ops",
    )

    /** Active-variant block filter (history-replay.ts filterBlocksForActiveVariant). */
    fun filterBlocksForActiveVariant(message: ChatMessage, blocks: List<ChatBlock>): List<ChatBlock> {
        val variants = message.variantItems() ?: return blocks
        if (variants.isEmpty()) return blocks
        val owned = variants.flatMap { it.blockIds.orEmpty() }.toSet()
        val activeVariant = variants.firstOrNull { it.id == message.links.activeVariantId }
        val active = (activeVariant?.blockIds ?: message.blockIds).toSet()
        return blocks.filter { it.id !in owned || it.id in active }
    }

    /** Desktop order check: pairs [call, result] contiguous before the content row. */
    fun isToolCallBlock(type: String): Boolean = type in TOOL_CALL_BLOCK_TYPES
}
