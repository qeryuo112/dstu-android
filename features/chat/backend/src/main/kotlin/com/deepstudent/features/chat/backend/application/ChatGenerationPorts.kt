package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentRecord
import com.deepstudent.features.chat.api.ChatCompactionReceipt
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
    suspend fun reserveContinuation(plan: ChatGenerationPlan, slot: ChatGenerationSlot, observed: ChatTurnUsage?, at: Instant): Unit =
        missingRoundStore()
    suspend fun reserveToolBatch(plan: ChatGenerationPlan, slot: ChatGenerationSlot, count: Int, at: Instant): Unit = missingRoundStore()
    suspend fun reservePtcAllowance(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        maxCalls: Int,
        maxWallMillis: Long,
        at: Instant,
    ): Long = missingRoundStore()
    suspend fun reserveSubagentAllowance(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        request: ChatSubagentAllowanceRequest,
        observed: ChatTurnUsage?,
        at: Instant,
    ): ChatSubagentAllowance = missingRoundStore()
    suspend fun publishToolBatch(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        blocks: List<ChatGenerationToolBlock>,
        at: Instant,
    ): Unit = missingRoundStore()
    suspend fun settle(plan: ChatGenerationPlan, slot: ChatGenerationSlot, outcome: ChatVariantOutcome, at: Instant)
    suspend fun complete(plan: ChatGenerationPlan, at: Instant): RuntimeState
    suspend fun cancel(plan: ChatGenerationPlan, at: Instant)
    suspend fun cancelBeforeAdmission(taskId: TaskId, generation: Long, sessionId: String, at: Instant)
    suspend fun interrupt(taskId: TaskId, generation: Long, at: Instant)
    suspend fun rejectGoalBeforeAdmission(rejection: com.deepstudent.features.chat.backend.goal.ChatGoalRejection): Unit =
        missingRoundStore()
}

private fun missingRoundStore(): Nothing = throw DstuException(
    DstuError.internal("CHAT_GENERATION_ROUND_STORE_UNSUPPORTED", "chat generation round storage is not implemented"),
)

enum class ChatVariantPhase(val wire: String) {
    SUCCESS("success"),
    ERROR("error"),
    CANCELLED("cancelled"),
    INTERRUPTED("interrupted"),
}

class ChatVariantOutcome(
    val phase: ChatVariantPhase,
    val usage: ChatTurnUsage? = null,
    val metadata: JsonValue.Object? = null,
    val goalStop: com.deepstudent.features.chat.api.goal.ChatGoalStatus? = null,
)

fun interface PreparedChatGeneration {
    suspend fun collect(scope: ChatGenerationRunScope, sink: ChatTurnEventSink): JsonValue.Object?
}

class ChatVariantCall(
    val usage: ChatTurnUsageMetadata,
    val stream: PreparedChatGeneration,
    val inputTokens: Long,
    val attachments: List<ChatAttachmentRecord>,
)

fun interface ChatGenerationTransport {
    suspend fun prepare(plan: ChatGenerationPlan, slot: ChatGenerationSlot): ChatVariantCall

    /** Publishes a committed revision transition even when preparation later rejects the slot. */
    suspend fun prepareWithCompaction(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        acceptCommittedHistory: (ChatCompactionReceipt) -> Unit,
    ): ChatVariantCall = prepare(plan, slot)
}
