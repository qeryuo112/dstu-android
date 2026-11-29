package com.deepstudent.features.chat.backend.context

import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatMessage

/**
 * One snapshot message → legacy rows (desktop assistant tool pairs contiguous,
 * then the content row; workspace injections restore before the last user row).
 */
internal object MessageRowProjector {

    fun project(
        message: ChatMessage,
        blocks: List<ChatBlock>,
        replay: ToolPairBuilder.ReplayMeta,
        existing: MutableList<LegacyChatMessage>,
    ) {
        restoreWorkspaceInjections(message, blocks, existing)
        val contentBlocks = blocks.filter { it.type == "content" }
        val content = if (message.role == "user") {
            applyLlmOverride(contentBlocks, replay)
        } else {
            contentBlocks.joinToString("") { it.details.content.orEmpty() }
        }
        val toolBlocks = collectToolBlocks(blocks)
        val thinking = resolvedThinking(blocks, toolBlocks.isNotEmpty())
        if (message.role == "assistant") {
            appendToolPairs(message.id, toolBlocks, replay, existing)
        }
        val images = AttachmentViews.images(message)
        val documents = AttachmentViews.documents(message)
        if (!isEmptyRow(content, images, documents, thinking)) {
            existing.add(buildRow(message, content, thinking, images, documents))
        }
    }

    private fun restoreWorkspaceInjections(message: ChatMessage, blocks: List<ChatBlock>, existing: MutableList<LegacyChatMessage>) {
        if (message.role != "assistant") return
        val lastUser = existing.indexOfLast { it.role == "user" && it.metadata?.workspaceInjection != true }
        val insertAt = if (lastUser == -1) existing.size else lastUser + 1
        val injections = blocks.filter { it.type == "workspace_injection" }.mapNotNull { block ->
            block.details.content?.takeIf(String::isNotEmpty)?.let { content ->
                makeEmptyMessage("user", content).copy(metadata = MessageMetadata(workspaceInjection = true))
            }
        }
        existing.addAll(insertAt, injections)
    }

    /** Blocks in order: pending thinking joined before each tool call. */
    private fun collectToolBlocks(blocks: List<ChatBlock>): List<Pair<String?, ChatBlock>> {
        val tools = mutableListOf<Pair<String?, ChatBlock>>()
        var pendingThinking: String? = null
        for (block in blocks) {
            when (block.type) {
                "thinking" -> pendingThinking = joinThinking(pendingThinking, block.details.content)

                else -> if (block.isPersistedToolResult()) {
                    tools.add(pendingThinking to block)
                    pendingThinking = null
                }
            }
        }
        return tools
    }

    private fun ChatBlock.isPersistedToolResult(): Boolean = ToolPairBuilder.isToolCallBlock(type) && when (status) {
        "success" -> details.toolOutput != null
        "error" -> details.toolOutput != null || !details.error.isNullOrEmpty()
        else -> false
    }

    private fun joinThinking(current: String?, added: String?): String? {
        if (added.isNullOrEmpty()) return current
        return if (current == null) added else "$current\n$added"
    }

    private fun resolvedThinking(blocks: List<ChatBlock>, hasTools: Boolean): String? {
        if (hasTools) return null
        return blocks.filter { it.type == "thinking" }
            .mapNotNull { it.details.content?.takeIf { v -> v.isNotEmpty() } }
            .joinToString("")
            .ifEmpty { null }
    }

    private fun applyLlmOverride(contentBlocks: List<ChatBlock>, replay: ToolPairBuilder.ReplayMeta): String {
        for (block in contentBlocks) {
            val value = replay.llmContentByBlock[block.id] ?: block.storage.llmContent ?: continue
            if (value.isNotEmpty()) return value
            break
        }
        return contentBlocks.joinToString("") { it.details.content.orEmpty() }
    }

    private fun appendToolPairs(
        messageId: String,
        tools: List<Pair<String?, ChatBlock>>,
        replay: ToolPairBuilder.ReplayMeta,
        existing: MutableList<LegacyChatMessage>,
    ) {
        for ((reasoning, tool) in tools) {
            val pair = ToolPairBuilder.buildToolPair(tool.toToolBlock(), replay, reasoning)
            existing.add(pair.call.copy(header = pair.call.header.copy(sourceMessageId = messageId)))
            existing.add(pair.result.copy(header = pair.result.header.copy(sourceMessageId = messageId)))
        }
    }

    private fun ChatBlock.toToolBlock() = ToolPairBuilder.ToolBlock(
        blockId = id,
        toolName = details.toolName,
        toolInput = details.toolInput ?: com.deepstudent.core.common.json.JsonValue.Null,
        toolOutput = details.toolOutput ?: com.deepstudent.core.common.json.JsonValue.Null,
        status = status,
        error = details.error,
        storedCallId = storage.toolCallId,
        storedRoundText = storage.roundText,
    )

    private fun isEmptyRow(
        content: String,
        images: List<MultimodalContentPart.ImageUrl>,
        documents: List<DocAttachment>?,
        thinking: String?,
    ): Boolean = content.isEmpty() && images.isEmpty() && documents == null &&
        (thinking == null || thinking.isBlank())

    private fun buildRow(
        message: ChatMessage,
        content: String,
        thinking: String?,
        images: List<MultimodalContentPart.ImageUrl>,
        documents: List<DocAttachment>?,
    ): LegacyChatMessage = makeEmptyMessage(
        message.role,
        if (content.isEmpty() && message.role == "user") "[用户发送了附件]" else content,
    ).copy(
        header = MessageHeader(
            persistentStableId = message.links.persistentStableId,
            thinkingContent = thinking,
            sourceMessageId = message.id,
        ),
        attachments = MessageAttachments(
            docAttachments = documents,
            multimodalContent = images.takeIf { it.isNotEmpty() }?.let { listOf(textPart(content)) + it },
        ),
        metadata = CanonicalContentDecoder.metadataOf(message),
    )
}
