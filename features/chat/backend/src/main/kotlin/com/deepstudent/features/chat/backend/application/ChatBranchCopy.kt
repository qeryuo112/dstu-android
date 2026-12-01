package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockStorage
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatBranchIds
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.ChatVariant
import com.deepstudent.features.chat.api.SessionStorage
import com.deepstudent.features.chat.api.chatMissingMessage
import java.time.Instant
import java.util.UUID

class ChatBranchPlan(val conversation: ChatConversation, val ids: ChatBranchIds)

object ChatBranchCopy {
    fun plan(
        source: ChatConversation,
        cutMessageId: String,
        at: Instant,
        sourceCompactionId: String? = null,
        additionalSummaryId: String? = null,
        nextId: (String) -> String = { prefix -> "${prefix}_${UUID.randomUUID()}" },
    ): ChatBranchPlan {
        val live = source.messages.filter { it.storage.deletedAt == null }
        val end = live.indexOfFirst { it.id == cutMessageId }
        if (end < 0) chatMissingMessage()
        val prefix = live.take(end + 1)
        val detached = live.firstOrNull { it.id == additionalSummaryId && it !in prefix }
        val messages = if (detached == null) prefix else prefix + detached
        val messageIds = messages.associate { it.id to nextId("msg") }
        val blocks = source.blocks.filter { it.messageId in messageIds && it.storage.deletedAt == null }
        val ids = ChatBranchIds(
            messages = messageIds,
            blocks = blocks.associate { it.id to nextId("blk") },
            variants = messages.flatMap { it.variantItems().orEmpty() }.mapNotNull(ChatVariant::id)
                .distinct().associateWith { nextId("var") },
        )
        val session = newSession(source.session, nextId("sess"), cutMessageId, sourceCompactionId, at)
        val remap = CopyIds(ids, session.id)
        val copy = ChatConversation(
            session,
            messages.map { remap.message(it, detached?.id) },
            blocks.map(remap::block),
        )
        return ChatBranchPlan(copy, ids)
    }

    private fun newSession(source: ChatSession, id: String, cut: String, compaction: String?, at: Instant): ChatSession = source.copy(
        id = id,
        mode = "chat",
        createdAt = at.toString(),
        updatedAt = at.toString(),
        persistStatus = "active",
        details = source.details.copy(
            title = source.details.title?.let { "$it (branch)" },
            metadata = branchMetadata(source, cut, compaction, at),
            summaryHash = null,
            titleLocked = true,
            clear = emptySet(),
        ),
        storage = SessionStorage(),
    )

    private fun branchMetadata(source: ChatSession, cut: String, compaction: String?, at: Instant): JsonValue {
        val original = source.details.metadata ?: JsonValue.Object.EMPTY
        if (original !is JsonValue.Object) return original
        val metadata = original.asMap().toMutableMap()
        if (metadata.remove("super_agent") != null) metadata.remove("pinned")
        metadata["branchedFrom"] = JsonValue.Object.Builder().put("sessionId", source.id).put("messageId", cut)
            .put("compactionId", compaction?.let(JsonValue::text) ?: JsonValue.Null).put(
                "branchedAt",
                at.toString().removeSuffix("Z") + "+00:00",
            ).build()
        return JsonValue.Object.from(metadata)
    }
}

private class CopyIds(private val ids: ChatBranchIds, private val sessionId: String) {
    private val toolIds = ids.messages + ids.blocks

    fun message(source: ChatMessage, detachedSummaryId: String?): ChatMessage {
        val links = source.links
        val keepLineage = source.id != detachedSummaryId
        return ChatMessage(
            ids.messages.getValue(source.id),
            sessionId,
            source.role,
            source.blockIds.mapNotNull(ids.blocks::get),
            source.timestamp,
            links.copy(
                parentId = links.parentId?.let(ids.messages::get)?.takeIf { keepLineage },
                supersedes = links.supersedes?.let(ids.messages::get)?.takeIf { keepLineage },
                activeVariantId = links.activeVariantId?.let(ids.variants::get),
            ),
            source.payload.copy(
                variants = variants(source),
                sharedContext = sharedContext(source.payload.sharedContext),
                clear = emptySet(),
            ),
        )
    }

    fun block(source: ChatBlock): ChatBlock = source.copy(
        id = ids.blocks.getValue(source.id),
        messageId = ids.messages.getValue(source.messageId),
        details = source.details.copy(
            toolInput = source.details.toolInput?.let(::remapTool),
            toolOutput = source.details.toolOutput?.let(::remapTool),
            variantId = source.details.variantId?.let(ids.variants::get),
            clear = emptySet(),
        ),
        storage = BlockStorage(
            llmContent = source.storage.llmContent,
            toolCallId = source.storage.toolCallId,
            roundText = source.storage.roundText,
        ),
    )

    private fun variants(source: ChatMessage): JsonValue? {
        val original = source.payload.variants
        if (original !is JsonValue.Array) return original
        return JsonValue.array(
            source.variantItems().orEmpty().mapNotNull { variant ->
                val id = ids.variants[variant.id] ?: return@mapNotNull null
                JsonValue.Object.Builder().putAll(variant.value).put("id", id)
                    .put("blockIds", JsonValue.array(variant.blockIds.orEmpty().mapNotNull(ids.blocks::get).map(JsonValue::text))).build()
            },
        )
    }

    private fun sharedContext(source: JsonValue?): JsonValue? {
        if (source !is JsonValue.Object) return source
        val metadata = source.asMap().toMutableMap()
        for (key in sharedBlockFields) {
            val blockId = (metadata.remove(key) as? JsonValue.Text)?.value?.let(ids.blocks::get)
            if (blockId != null) metadata[key] = JsonValue.text(blockId)
        }
        return JsonValue.Object.from(metadata)
    }

    private fun remapTool(value: JsonValue): JsonValue = when (value) {
        is JsonValue.Text -> toolIds[value.value]?.let(JsonValue::text) ?: value
        is JsonValue.Array -> JsonValue.array(value.values.map(::remapTool))
        is JsonValue.Object -> JsonValue.Object.from(value.asMap().mapValues { remapTool(it.value) })
        else -> value
    }

    private companion object {
        val sharedBlockFields = listOf("ragBlockId", "memoryBlockId", "graphBlockId", "webSearchBlockId", "multimodalBlockId")
    }
}
