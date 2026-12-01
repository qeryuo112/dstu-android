package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatVariant
import com.deepstudent.features.chat.api.MessageField
import com.deepstudent.features.chat.api.chatConflict
import com.deepstudent.features.chat.api.chatInvalidOperation

object ChatVariantChanges {
    fun select(message: ChatMessage, variantId: String): ChatMessage {
        if (find(message, variantId).status == "error") {
            chatInvalidOperation("CHAT_VARIANT_NOT_ACTIVATABLE", "a failed variant cannot be activated")
        }
        return message.withVariants(message.variantItems().orEmpty(), variantId)
    }

    fun delete(message: ChatMessage, blocks: List<ChatBlock>, variantId: String): ChatVariantRemoval {
        val variant = find(message, variantId)
        val variants = message.variantItems().orEmpty()
        if (variants.size <= 1) chatInvalidOperation("CHAT_LAST_VARIANT", "the last variant cannot be deleted")
        if (variant.status == "streaming") chatConflict("CHAT_VARIANT_STREAMING", "a streaming variant cannot be deleted")
        val remaining = variants.filterNot { it.id == variantId }
        val removed = ownedBlocks(blocks, variant, remaining)
        val active = if (message.links.activeVariantId == variantId) replacement(remaining) else message.links.activeVariantId
        val updated = message.withVariants(remaining, active).copy(blockIds = message.blockIds.filterNot(removed::contains))
        return ChatVariantRemoval(updated, removed, remaining.size)
    }

    fun find(message: ChatMessage, id: String): ChatVariant = message.variantItems()?.firstOrNull { it.id == id }
        ?: chatInvalidOperation("CHAT_VARIANT_NOT_FOUND", "chat variant not found")

    fun ownedBlocks(blocks: List<ChatBlock>, variant: ChatVariant, remaining: List<ChatVariant>): Set<String> {
        val listed = variant.blockIds.orEmpty().toSet()
        val protected = remaining.flatMap { it.blockIds.orEmpty() }.toSet()
        return blocks.filter { (it.id in listed || it.details.variantId == variant.id) && it.id !in protected }
            .mapTo(linkedSetOf(), ChatBlock::id)
    }

    fun ChatMessage.withVariants(variants: List<ChatVariant>, active: String?): ChatMessage = copy(
        links = links.copy(activeVariantId = active),
        payload = payload.copy(
            variants = JsonValue.array(variants.map(ChatVariant::value)),
            clear = if (active == null) payload.clear + MessageField.ACTIVE_VARIANT_ID else payload.clear - MessageField.ACTIVE_VARIANT_ID,
        ),
    )

    private fun replacement(variants: List<ChatVariant>): String? {
        for (status in listOf("success", "pending", "streaming", "cancelled")) {
            variants.firstOrNull { it.status == status }?.let { return it.id }
        }
        return (variants.firstOrNull { it.status != "error" } ?: variants.firstOrNull())?.id
    }
}

class ChatVariantRemoval(val message: ChatMessage, val blockIds: Set<String>, val remainingCount: Int)
