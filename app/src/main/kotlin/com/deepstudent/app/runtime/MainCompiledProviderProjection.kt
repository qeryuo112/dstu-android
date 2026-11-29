package com.deepstudent.app.runtime

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.backend.context.LegacyChatMessage
import com.deepstudent.features.chat.backend.context.LegacyToolCall
import com.deepstudent.features.chat.backend.context.MultimodalContentPart
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderNativeMessage
import com.deepstudent.services.providers.api.ProviderRole

internal class MainCompiledProviderProjection(conversation: ChatConversation?) {
    private val sourceMessages = conversation?.messages.orEmpty().associateBy(ChatMessage::id)
    private val sourceBlocks = conversation?.blocks.orEmpty().filter { it.storage.deletedAt == null }.groupBy { it.messageId }

    fun message(row: LegacyChatMessage): ProviderMessage {
        val role = ProviderRole.entries.first { it.wireName == row.role }
        val text = row.attachments.multimodalContent?.filterIsInstance<MultimodalContentPart.Text>()
            ?.joinToString("\n") { it.text } ?: row.content
        return when (role) {
            ProviderRole.USER -> ProviderMessage(role, text, nativeContent = userNative(row))
            ProviderRole.ASSISTANT -> assistant(row, text)
            ProviderRole.TOOL -> tool(row, text)
            ProviderRole.SYSTEM -> ProviderMessage(role, text)
        }
    }

    private fun assistant(row: LegacyChatMessage, text: String): ProviderMessage {
        val source = row.header.sourceMessageId?.let(sourceMessages::get)
        val call = row.toolCall
        if (call == null) {
            val thinking = row.header.thinkingContent
            return source?.let { storedAssistantReplay(it, text, thinking) }
                ?: ProviderMessage(ProviderRole.ASSISTANT, text, reasoningContent = thinking)
        }
        val pair = source?.let {
            storedToolHistory(it, sourceBlocks[it.id].orEmpty()).chunked(2).firstOrNull { pair ->
                pair.last().toolCallId ==
                    call.id
            }
        }
        val metadata = pair?.firstOrNull()
        return ProviderMessage(
            ProviderRole.ASSISTANT,
            text,
            toolCallsJson = encodeCall(call),
            reasoningContent = metadata?.reasoningContent,
            responses = metadata?.responses,
            nativeContent = metadata?.nativeContent,
        )
    }

    private fun tool(row: LegacyChatMessage, text: String): ProviderMessage {
        val id = checkNotNull(row.toolResult).callId
        val source = row.header.sourceMessageId?.let(sourceMessages::get)
        val name = source?.let { storedToolHistory(it, sourceBlocks[it.id].orEmpty()).firstOrNull { part -> part.toolCallId == id }?.name }
        return ProviderMessage(ProviderRole.TOOL, text, name = name, toolCallId = id)
    }

    private fun userNative(row: LegacyChatMessage): ProviderNativeMessage? {
        val images = row.attachments.multimodalContent.orEmpty().filterIsInstance<MultimodalContentPart.ImageUrl>()
            .map { "data:${it.mediaType};base64,${it.base64}" }
        return images.takeIf { it.isNotEmpty() }?.let { ProviderNativeMessage(imageDataUrls = it) }
    }

    private fun encodeCall(call: LegacyToolCall): String = JsonValue.array(
        listOf(
            JsonValue.Object.Builder().put("id", call.id).put("type", "function")
                .put(
                    "function",
                    JsonValue.Object.Builder().put("name", call.toolName).put("arguments", call.argsJson.literal()).build(),
                ).build(),
        ),
    ).literal()
}
