package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentRecord
import com.deepstudent.features.chat.api.ChatGenerationReadback
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnEventSink
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.services.runtime.api.RuntimeState
import java.time.Instant

interface ChatGenerationStore {
    suspend fun source(sessionId: String): ChatGenerationSource
    suspend fun readback(taskId: TaskId, generation: Long): ChatGenerationReadback?
    suspend fun begin(plan: ChatGenerationPlan, attachments: List<ChatAttachmentRecord> = emptyList())
    suspend fun start(plan: ChatGenerationPlan, slot: ChatGenerationSlot, at: Instant)
    suspend fun append(plan: ChatGenerationPlan, slot: ChatGenerationSlot, blocks: List<ChatTurnBlock>, at: Instant)
    suspend fun settle(plan: ChatGenerationPlan, slot: ChatGenerationSlot, outcome: ChatVariantOutcome, at: Instant)
    suspend fun complete(plan: ChatGenerationPlan, at: Instant): RuntimeState
    suspend fun cancel(plan: ChatGenerationPlan, at: Instant)
    suspend fun cancelBeforeAdmission(taskId: TaskId, generation: Long, sessionId: String, at: Instant)
    suspend fun interrupt(taskId: TaskId, generation: Long, at: Instant)
}

enum class ChatVariantPhase(val wire: String) {
    SUCCESS("success"),
    ERROR("error"),
    CANCELLED("cancelled"),
    INTERRUPTED("interrupted"),
}

class ChatVariantOutcome(val phase: ChatVariantPhase, val usage: ChatTurnUsage? = null, val metadata: JsonValue.Object? = null)

fun interface PreparedChatGeneration {
    suspend fun collect(sink: ChatTurnEventSink): JsonValue.Object?
}

class ChatVariantCall(
    val usage: ChatTurnUsageMetadata,
    val stream: PreparedChatGeneration,
    val inputTokens: Long,
    val attachments: List<ChatAttachmentRecord>,
)

fun interface ChatGenerationTransport {
    suspend fun prepare(plan: ChatGenerationPlan, slot: ChatGenerationSlot): ChatVariantCall
}
