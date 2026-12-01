package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.BlockTiming
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatVariant
import com.deepstudent.features.chat.api.chatConflict
import com.deepstudent.features.chat.backend.application.AssistantBlockLimits
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.chat.backend.application.ChatVariantChanges
import com.deepstudent.features.chat.backend.application.ChatVariantOutcome
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import java.time.Instant

internal fun SqlOperations.persistVariantDelta(
    run: StoredChatGeneration,
    slot: ChatGenerationSlot,
    blocks: List<ChatTurnBlock>,
    at: Instant,
) {
    val last = blocks.lastOrNull() ?: return
    val message = generationAssistant(run)
    val owner = run.blockVariantId(slot.id)
    val type = turnBlockType(last)
    val index = visibleBlockIndex(run, slot.id, last.id, type)
    val timing = BlockTiming(
        startedAt = turnBlockStartedAt(last.id) ?: at.toEpochMilli(),
        firstChunkAt = turnBlockFirstChunkAt(last.id) ?: at.toEpochMilli(),
    )
    putBlock(
        ChatBlock(last.id, run.assistantId, type, "running", index, BlockDetails(content = last.text, variantId = owner), timing),
        run.sessionId,
    )
    appendGenerationBlockReferences(message, owner, listOf(last.id))
}

internal fun StoredChatGeneration.blockVariantId(slotId: String): String? = slotId.takeIf { variantResponse }

internal fun SqlReadOperations.nextGenerationBlockIndex(run: StoredChatGeneration): Long = query(
    "SELECT MAX(block_index) FROM chat_v2_blocks WHERE message_id=?",
    listOf(text(run.assistantId)),
) { if (it.isNull(0)) 0L else Math.addExact(it.long(0), 1L) }.single()

internal fun SqlReadOperations.requireVariantBlockCapacity(run: StoredChatGeneration, slotId: String, added: Int) {
    val count = query(
        "SELECT COUNT(*) FROM chat_v2_blocks WHERE message_id=? AND variant_id IS ? AND deleted_at IS NULL",
        listOf(text(run.assistantId), text(run.blockVariantId(slotId))),
    ) { it.long(0) }.single()
    check(added.toLong() <= AssistantBlockLimits().maxBlocks.toLong() - count) { "chat variant block limit exceeded" }
}

private fun SqlReadOperations.visibleBlockIndex(run: StoredChatGeneration, slotId: String, blockId: String, type: String): Long {
    val owner = run.blockVariantId(slotId)
    val existing = query(
        "SELECT message_id,variant_id,block_type,block_index,deleted_at FROM chat_v2_blocks WHERE id=?",
        listOf(text(blockId)),
    ) { row ->
        val variant = if (row.isNull(1)) null else row.text(1)
        check(row.text(0) == run.assistantId && variant == owner && row.text(2) == type && row.isNull(4)) {
            "existing block does not belong to this variant's visible stream"
        }
        row.long(3)
    }.singleOrNull()
    if (existing != null) return existing
    requireVariantBlockCapacity(run, slotId, 1)
    return nextGenerationBlockIndex(run)
}

internal fun SqlOperations.appendGenerationBlockReferences(message: ChatMessage, variantId: String?, ids: List<String>) {
    val updated = if (variantId == null) {
        message
    } else {
        message.changeVariant(variantId) { variant ->
            val blockIds = (ChatVariant(variant).blockIds.orEmpty() + ids).distinct()
            variant.with("blockIds", JsonValue.array(blockIds.map(JsonValue::text)))
        }
    }
    putMessage(updated.copy(blockIds = (message.blockIds + ids).distinct()))
}

internal fun SqlOperations.settleVariantBlocks(run: StoredChatGeneration, id: String, state: String, at: Instant) {
    val status = if (state == "success") "success" else "error"
    val error = if (status == "error") "chat variant $state" else null
    execute(
        """UPDATE chat_v2_blocks SET status=?,error=?,ended_at=?
           WHERE message_id=? AND variant_id IS ? AND status IN ('pending','running')
        """.trimIndent(),
        listOf(text(status), text(error), integer(at.toEpochMilli()), text(run.assistantId), text(id.takeIf { run.variantResponse })),
    )
}

internal fun SqlOperations.updateVariantPhase(run: StoredChatGeneration, id: String, state: String, outcome: ChatVariantOutcome? = null) {
    val message = generationAssistant(run)
    if (!run.variantResponse) {
        val metadata = outcome?.metadata ?: return
        putMessage(message.copy(payload = message.payload.copy(metadata = merge(message.payload.metadata, metadata))))
        return
    }
    val updated = message.changeVariant(id) { variant -> variant.phase(state, outcome) }
    putMessage(updated)
}

internal fun SqlOperations.convergeVariants(
    run: StoredChatGeneration,
    plan: com.deepstudent.features.chat.backend.application.ChatGenerationPlan,
    at: Instant,
) {
    if (!run.variantResponse) return
    val message = generationAssistant(run)
    val variants = message.variantItems().orEmpty()
    val selected = if (plan.request.intent is ChatGenerationIntent.RetryVariants) {
        val successful = variants.filter { it.status == "success" }.mapTo(hashSetOf(), ChatVariant::id)
        plan.slots.lastOrNull { it.id in successful }?.id ?: message.links.activeVariantId
    } else {
        firstSettledVariant(variants)
    }
    if (selected == message.links.activeVariantId) return
    val updated = with(ChatVariantChanges) { message.withVariants(variants, selected) }
    putMessage(updated)
    applySelectedSkills(updated, at)
}

private fun firstSettledVariant(variants: List<ChatVariant>): String? {
    val ordered = variants.sortedWith(compareBy<ChatVariant> { it.createdAt ?: Long.MAX_VALUE }.thenBy { it.id })
    return (ordered.firstOrNull { it.status == "success" } ?: ordered.firstOrNull { it.status == "cancelled" } ?: ordered.firstOrNull())?.id
}

internal fun com.deepstudent.platform.database.SqlReadOperations.generationAssistant(run: StoredChatGeneration): ChatMessage =
    readChatMessage(run.assistantId, run.sessionId) ?: chatConflict("CHAT_HISTORY_CONFLICT", "active assistant message no longer exists")

private fun ChatMessage.changeVariant(id: String, change: (JsonValue.Object) -> JsonValue.Object): ChatMessage {
    val variants = variantItems().orEmpty()
    if (variants.none { it.id == id }) chatConflict("CHAT_HISTORY_CONFLICT", "active chat variant no longer exists")
    return with(ChatVariantChanges) {
        withVariants(
            variants.map {
                if (it.id ==
                    id
                ) {
                    ChatVariant(change(it.value))
                } else {
                    it
                }
            },
            links.activeVariantId,
        )
    }
}

private fun JsonValue.Object.phase(state: String, outcome: ChatVariantOutcome?): JsonValue.Object {
    val next = JsonValue.Object.Builder().putAll(JsonValue.Object.from(asMap() - "error")).put("status", state)
    if (state == "error" || state == "interrupted") next.put("error", "chat variant $state")
    outcome?.metadata?.let { next.put("meta", merge(this["meta"], it)) }
    outcome?.usage?.let { next.put("usage", it.variantUsage()) }
    return next.build()
}

private fun ChatTurnUsage.variantUsage(): JsonValue.Object = JsonValue.Object.Builder()
    .putIfNotNull("promptTokens", promptTokens?.let(JsonValue::integer))
    .putIfNotNull("completionTokens", completionTokens?.let(JsonValue::integer))
    .putIfNotNull("totalTokens", totalTokens?.let(JsonValue::integer))
    .putIfNotNull("reasoningTokens", reasoningTokens?.let(JsonValue::integer))
    .putIfNotNull("cachedTokens", cachedTokens?.let(JsonValue::integer))
    .putIfNotNull("cacheWriteTokens", cacheWriteTokens?.let(JsonValue::integer))
    .put("source", accounting.source.wireValue).build()

private fun JsonValue.Object.with(key: String, value: JsonValue) = JsonValue.Object.from(asMap() + (key to value))
private fun merge(existing: JsonValue?, next: JsonValue.Object) =
    JsonValue.Object.from((existing as? JsonValue.Object)?.asMap().orEmpty() + next.asMap())
