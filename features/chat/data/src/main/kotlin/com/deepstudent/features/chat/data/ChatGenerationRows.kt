package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.features.chat.api.chatConflict
import com.deepstudent.features.chat.backend.application.ChatGenerationAttempt
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.chat.backend.application.ChatVariantChanges
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import java.time.Instant
import java.util.UUID

internal fun SqlDatabase.ensureChatGenerationSchema() = transaction {
    execute(
        """CREATE TABLE IF NOT EXISTS __android_chat_generation(
        task_id TEXT NOT NULL,generation INTEGER NOT NULL,session_id TEXT NOT NULL,assistant_id TEXT NOT NULL,
        variant_response INTEGER NOT NULL,state TEXT NOT NULL,PRIMARY KEY(task_id,generation))
        """.trimIndent(),
    )
    execute(
        """CREATE UNIQUE INDEX IF NOT EXISTS __android_chat_generation_live ON __android_chat_generation(session_id)
            WHERE state='running'
        """.trimIndent(),
    )
    execute(
        """CREATE TABLE IF NOT EXISTS __android_chat_generation_slots(
        task_id TEXT NOT NULL,generation INTEGER NOT NULL,variant_id TEXT NOT NULL,position INTEGER NOT NULL,
        state TEXT NOT NULL,PRIMARY KEY(task_id,generation,variant_id),
        FOREIGN KEY(task_id,generation) REFERENCES __android_chat_generation(task_id,generation))
        """.trimIndent(),
    )
    createVariantUsageOutbox()
}

internal fun SqlReadOperations.hasLiveChatGeneration(sessionId: String): Boolean {
    val exists = query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='__android_chat_generation'") { it.long(0) }.isNotEmpty()
    return exists && query(
        "SELECT 1 FROM __android_chat_generation WHERE session_id=? AND state='running'",
        listOf(text(sessionId)),
    ) { it.long(0) }.isNotEmpty()
}

internal fun SqlReadOperations.requireIdleChatGeneration(sessionId: String) {
    if (hasLiveChatGeneration(sessionId)) chatConflict("CHAT_SESSION_STREAMING", "another turn is still streaming in this chat")
}

internal fun SqlReadOperations.readGeneration(taskId: TaskId, generation: Long): StoredChatGeneration? = query(
    "SELECT session_id,assistant_id,variant_response,state FROM __android_chat_generation WHERE task_id=? AND generation=?",
    generationArgs(taskId, generation),
) { StoredChatGeneration(taskId, generation, it.text(0), it.text(1), it.long(2) != 0L, it.text(3)) }.singleOrNull()

internal class StoredChatGeneration(
    val taskId: TaskId,
    val generation: Long,
    val sessionId: String,
    val assistantId: String,
    val variantResponse: Boolean,
    val state: String,
) {
    fun args() = generationArgs(taskId, generation)
}

internal fun SqlReadOperations.slotStates(run: StoredChatGeneration) = query(
    "SELECT variant_id,state FROM __android_chat_generation_slots WHERE task_id=? AND generation=? ORDER BY position",
    run.args(),
) { it.text(0) to it.text(1) }.toMap(linkedMapOf())

internal fun SqlOperations.writeGeneration(plan: ChatGenerationPlan) {
    val identity = plan.attempt.args()
    execute(
        "INSERT INTO __android_chat_generation VALUES(?,?,?,?,?,'running')",
        identity + listOf(
            text(plan.request.sessionId),
            text(plan.assistantId),
            integer(if (plan.variantResponse) 1L else 0L),
        ),
    )
    for (slot in plan.slots) {
        execute(
            "INSERT INTO __android_chat_generation_slots VALUES(?,?,?,?,'pending')",
            identity + listOf(text(slot.id), integer(slot.index.toLong())),
        )
    }
}

internal fun SqlOperations.writeSlotState(run: StoredChatGeneration, variantId: String, state: String) = execute(
    "UPDATE __android_chat_generation_slots SET state=? WHERE task_id=? AND generation=? AND variant_id=?",
    listOf(text(state)) + run.args() + text(variantId),
)

internal fun SqlOperations.finishGeneration(run: StoredChatGeneration, state: String) = execute(
    "UPDATE __android_chat_generation SET state=? WHERE task_id=? AND generation=?",
    listOf(text(state)) + run.args(),
)

internal fun SqlOperations.applyGenerationStart(plan: ChatGenerationPlan) {
    val sessionId = plan.request.sessionId
    val now = plan.attempt.startedAt
    val before = readChat(sessionId)
    before?.session?.requireWritable()
    if (plan.input.rewind != null) applyRewind(checkNotNull(before), plan, now)
    if (before == null) putSession(ChatSession(sessionId, "chat", now.toString(), now.toString()))
    val retryVariants = plan.request.intent is com.deepstudent.features.chat.api.ChatGenerationIntent.RetryVariants
    if (retryVariants) {
        val current = checkNotNull(before)
        val assistant = current.messages.first { it.id == plan.assistantId }
        putMessage(resetTargetVariants(assistant, current.blocks.filter { it.messageId == assistant.id }, plan.slots))
        return
    }
    if (plan.request.intent is com.deepstudent.features.chat.api.ChatGenerationIntent.Send && plan.goal?.wake != true) saveNewUser(plan)
    val meta = JsonValue.Object.Builder().put("chatParams", JsonValue.Object.Builder().put("multiVariantMode", true).build()).build()
    val assistant = ChatMessage(
        plan.assistantId,
        sessionId,
        "assistant",
        emptyList(),
        assistantTimestamp(before, plan),
        payload = MessagePayload(metadata = meta.takeIf { plan.variantResponse }),
    )
    putMessage(if (plan.variantResponse) newVariantMessage(plan, assistant) else assistant)
}

private fun assistantTimestamp(before: com.deepstudent.features.chat.api.ChatConversation?, plan: ChatGenerationPlan): Long =
    before?.messages?.firstOrNull { it.id == plan.assistantId }?.timestamp ?: (plan.user.timestamp + 1)

private fun SqlOperations.applyRewind(history: com.deepstudent.features.chat.api.ChatConversation, plan: ChatGenerationPlan, at: Instant) {
    val rewind = checkNotNull(plan.input.rewind)
    val target = rewind.reusedAssistantId ?: rewind.user.id
    invalidateRewoundCompaction(history, target, plan.removedIds, at)
    rewind.editedBlock?.let { block ->
        putMessage(rewind.user)
        putBlock(block, rewind.user.sessionId)
        execute("UPDATE chat_v2_blocks SET llm_content=NULL WHERE id=? AND llm_content IS NOT NULL", listOf(text(block.id)))
    }
    for (id in plan.removedIds) {
        execute(
            "DELETE FROM chat_v2_messages WHERE id=? AND session_id=?",
            listOf(text(id), text(plan.request.sessionId)),
        )
    }
}

private fun SqlOperations.saveNewUser(plan: ChatGenerationPlan) {
    val message = plan.user
    val blockId = generationId(plan.attempt, "user:block", "blk")
    putMessage(message.copy(blockIds = listOf(blockId)))
    putBlock(
        com.deepstudent.features.chat.api.ChatBlock(
            blockId,
            message.id,
            "content",
            "success",
            0L,
            com.deepstudent.features.chat.api.BlockDetails(content = plan.prompt),
        ),
        message.sessionId,
    )
}

private fun newVariantMessage(plan: ChatGenerationPlan, assistant: ChatMessage): ChatMessage {
    val variants = plan.slots.map { slot ->
        com.deepstudent.features.chat.api.ChatVariant(
            JsonValue.Object.Builder().put("id", slot.id)
                .put("modelId", slot.model.modelId).put("configId", slot.model.configId).put("blockIds", JsonValue.array(emptyList()))
                .put("status", "pending").put("createdAt", plan.attempt.startedAt.toEpochMilli()).build(),
        )
    }
    return with(ChatVariantChanges) { assistant.withVariants(variants, variants.first().id) }
}

private fun SqlOperations.resetTargetVariants(
    message: ChatMessage,
    blocks: List<com.deepstudent.features.chat.api.ChatBlock>,
    slots: List<ChatGenerationSlot>,
): ChatMessage {
    val changes = slots.associateBy(ChatGenerationSlot::id)
    val variants = message.variantItems().orEmpty()
    val retained = variants.filterNot { it.id in changes }
    val removed = variants.filter { it.id in changes }.flatMap { ChatVariantChanges.ownedBlocks(blocks, it, retained) }.toSet()
    deleteVariantBlocks(message.id, removed)
    val reset = variants.map { variant ->
        val slot = changes[variant.id] ?: return@map variant
        val fresh = JsonValue.Object.Builder().put("status", "pending").put("blockIds", JsonValue.array(emptyList()))
            .put("modelId", slot.model.modelId).put("configId", slot.model.configId).build()
        com.deepstudent.features.chat.api.ChatVariant(variant.value.resetReply(fresh))
    }
    return with(ChatVariantChanges) { message.withVariants(reset, message.links.activeVariantId) }
        .copy(blockIds = message.blockIds.filterNot(removed::contains))
}

private fun JsonValue.Object.resetReply(fresh: JsonValue.Object): JsonValue.Object {
    val fields = (asMap() - setOf("error", "usage") + fresh.asMap()).toMutableMap()
    val metadata = fields["meta"] as? JsonValue.Object
    if (metadata != null) {
        val kept = JsonValue.Object.from(metadata.asMap() - PREVIOUS_REPLY_FIELDS)
        if (kept.isEmpty()) fields.remove("meta") else fields["meta"] = kept
    }
    return JsonValue.Object.from(fields)
}

private val PREVIOUS_REPLY_FIELDS = setOf(
    "providerState",
    "stateScope",
    "responseReasoningItems",
    "openai_responses_web_search_items",
    "toolResults",
    "canonicalArtifacts",
    "executionSnapshot",
    "toolFacePrefix",
)

internal fun ChatGenerationAttempt.args() = generationArgs(taskId, generation)
private fun generationArgs(taskId: TaskId, generation: Long): List<SqlValue> = listOf(text(taskId.value), integer(generation))
internal fun generationId(attempt: ChatGenerationAttempt, purpose: String, prefix: String): String =
    "${prefix}_${UUID.nameUUIDFromBytes("${attempt.taskId.value}:${attempt.generation}:$purpose".encodeToByteArray())}"

internal fun StoredChatGeneration.budgetAttempt(variantId: String) = ChatBudgetAttempt(
    TaskId.parse("task_${UUID.nameUUIDFromBytes("${taskId.value}:$generation:$variantId:budget".encodeToByteArray())}"),
    generation,
)
