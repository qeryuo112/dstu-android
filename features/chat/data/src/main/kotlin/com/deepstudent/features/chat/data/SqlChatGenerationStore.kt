package com.deepstudent.features.chat.data

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatAttachmentRecord
import com.deepstudent.features.chat.api.ChatBudgetPolicy
import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnIds
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.features.chat.api.chatConflict
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.chat.backend.application.ChatGenerationSource
import com.deepstudent.features.chat.backend.application.ChatGenerationStore
import com.deepstudent.features.chat.backend.application.ChatGenerationToolBlock
import com.deepstudent.features.chat.backend.application.ChatSubagentAllowance
import com.deepstudent.features.chat.backend.application.ChatSubagentAllowanceRequest
import com.deepstudent.features.chat.backend.application.ChatVariantOutcome
import com.deepstudent.features.chat.backend.application.ChatVariantPhase
import com.deepstudent.features.chat.data.goal.claimGoalTurn
import com.deepstudent.features.chat.data.goal.ensureGoalRuntimeSchema
import com.deepstudent.features.chat.data.goal.finishGoalTurn
import com.deepstudent.features.chat.data.goal.rejectUnclaimedGoal
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant

class SqlChatGenerationStore(private val database: () -> SqlDatabase, budgetPolicy: ChatBudgetPolicy? = null) : ChatGenerationStore {
    private val budget = budgetPolicy?.let(::SqlChatBudget)

    init {
        val db = database()
        db.ensureChatTurnSchema()
        db.ensureChatGenerationSchema()
        db.ensureGoalRuntimeSchema()
        budget?.initialize(db)
    }

    override suspend fun source(sessionId: String): ChatGenerationSource = withContext(Dispatchers.IO) {
        database().readSnapshot {
            requireIdleChatGeneration(sessionId)
            val chat = readChat(sessionId)
            chat?.session?.requireWritable()
            val history = chat?.let { ChatContextHistory(TurnSnapshot.freeze(it), activeChatCompaction(it.session)) }
            ChatGenerationSource(history, chatHistoryRevision(sessionId))
        }
    }

    override suspend fun readback(taskId: TaskId, generation: Long): com.deepstudent.features.chat.api.ChatGenerationReadback? =
        withContext(Dispatchers.IO) {
            database().readSnapshot {
                val run = readGeneration(taskId, generation) ?: return@readSnapshot null
                val message = readChatMessage(run.assistantId, run.sessionId) ?: return@readSnapshot null
                val blocks = readChatMessageBlocks(message.id, run.sessionId)
                com.deepstudent.features.chat.api.ChatGenerationReadback(run.sessionId, message, blocks)
            }
        }

    override suspend fun rejectGoalBeforeAdmission(rejection: com.deepstudent.features.chat.backend.goal.ChatGoalRejection) = write {
        rejectUnclaimedGoal(rejection)
    }

    override suspend fun begin(plan: ChatGenerationPlan, attachments: List<ChatAttachmentRecord>) = write {
        val session = plan.request.sessionId
        val attempt = plan.attempt
        requireIdleChatGeneration(session)
        if (readGeneration(attempt.taskId, attempt.generation) != null) {
            chatConflict("CHAT_REQUEST_REPLAY", "this chat task was already applied")
        }
        requireChatRevision(session, attempt.revision)
        claimGoalTurn(plan)
        applyGenerationStart(plan)
        applyGenerationAttachments(plan, attachments)
        writeGeneration(plan)
    }

    override suspend fun start(plan: ChatGenerationPlan, slot: ChatGenerationSlot, at: Instant) = write {
        val run = requireRunning(plan)
        check(slotStates(run)[slot.id] == "pending") { "variant already started" }
        slot.model.budget?.let { checkNotNull(budget).reserve(this, it, run.budgetAttempt(slot.id), at) }
        updateVariantPhase(run, slot.id, "streaming")
        writeSlotState(run, slot.id, "streaming")
    }

    override suspend fun append(plan: ChatGenerationPlan, slot: ChatGenerationSlot, blocks: List<ChatTurnBlock>, at: Instant) = write {
        persistVariantDelta(requireStreaming(plan, slot), slot, blocks, at)
    }

    override suspend fun reserveContinuation(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        observed: ChatTurnUsage?,
        at: Instant,
    ): Unit = write {
        val run = requireStreaming(plan, slot)
        if (slot.model.budget != null) {
            checkNotNull(budget).reserveContinuation(this, run.budgetAttempt(slot.id), observed, at)
        }
    }

    override suspend fun reserveToolBatch(plan: ChatGenerationPlan, slot: ChatGenerationSlot, count: Int, at: Instant): Unit = write {
        val run = requireStreaming(plan, slot)
        require(count > 0) { "empty tool batch" }
        requireVariantBlockCapacity(run, slot.id, count)
        if (slot.model.budget != null) {
            checkNotNull(budget).reserveToolBatch(this, run.budgetAttempt(slot.id), count, at)
        }
    }

    override suspend fun reservePtcAllowance(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        maxCalls: Int,
        maxWallMillis: Long,
        at: Instant,
    ): Long = write {
        val run = requireStreaming(plan, slot)
        if (slot.model.budget == null) {
            throw DstuException(DstuError.unavailable("CHAT_BUDGET_REQUIRED", "PTC requires an explicit parent chat budget"))
        }
        checkNotNull(budget).reservePtcAllowance(this, run.budgetAttempt(slot.id), maxCalls, maxWallMillis, at)
    }

    override suspend fun reserveSubagentAllowance(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        request: ChatSubagentAllowanceRequest,
        observed: ChatTurnUsage?,
        at: Instant,
    ): ChatSubagentAllowance = write {
        val run = requireStreaming(plan, slot)
        if (slot.model.budget == null || budget == null) subagentBudgetDenied("REQUIRED")
        budget.reserveSubagentAllowance(this, run.budgetAttempt(slot.id), request, observed, at)
    }

    override suspend fun publishToolBatch(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        blocks: List<ChatGenerationToolBlock>,
        at: Instant,
    ) = write {
        persistGenerationToolBatch(requireStreaming(plan, slot), slot.id, blocks, at)
    }

    override suspend fun settle(plan: ChatGenerationPlan, slot: ChatGenerationSlot, outcome: ChatVariantOutcome, at: Instant) = write {
        val run = requireRunning(plan)
        if (slotStates(run)[slot.id] !in LIVE_SLOT_STATES) return@write
        settleSlot(run, slot.id, outcome, at)
    }

    override suspend fun complete(plan: ChatGenerationPlan, at: Instant): RuntimeState = write {
        val run = requireRunning(plan)
        val states = slotStates(run).values
        check(states.none { it in LIVE_SLOT_STATES }) { "live variants remain" }
        val result = terminalState(states)
        convergeVariants(run, plan, at)
        finishGeneration(run, result)
        finishGoalTurn(run.taskId, run.generation, result, at)
        if (result != "interrupted") writeFact(run, plan, result, at)
        when (result) {
            "success" -> RuntimeState.COMPLETED
            "cancelled" -> RuntimeState.CANCELLED
            "error" -> RuntimeState.FAILED
            else -> RuntimeState.INTERRUPTED
        }
    }

    override suspend fun cancel(plan: ChatGenerationPlan, at: Instant) = write {
        val attempt = plan.attempt
        val run = readGeneration(attempt.taskId, attempt.generation)
        if (run == null) {
            rejectBeforeAdmission(attempt.taskId, attempt.generation, plan.request.sessionId, at)
            return@write
        }
        if (run.state != "running") return@write
        for ((id, state) in slotStates(run)) {
            if (state in LIVE_SLOT_STATES || state == "interrupted") settleSlot(run, id, ChatVariantOutcome(ChatVariantPhase.CANCELLED), at)
        }
        convergeVariants(run, plan, at)
        finishGeneration(run, "cancelled")
        finishGoalTurn(run.taskId, run.generation, "cancelled", at)
        writeFact(run, plan, "cancelled", at)
    }

    override suspend fun cancelBeforeAdmission(taskId: TaskId, generation: Long, sessionId: String, at: Instant) = write {
        rejectBeforeAdmission(taskId, generation, sessionId, at)
    }

    private fun SqlOperations.rejectBeforeAdmission(taskId: TaskId, generation: Long, sessionId: String, at: Instant) {
        if (readGeneration(taskId, generation) != null) return
        val id = "chat_generation:$taskId:$generation:cancelled"
        putFact(ChatTurnFact(id, taskId, generation, "cancelled", sessionId, id, at))
    }

    override suspend fun interrupt(taskId: TaskId, generation: Long, at: Instant) = write {
        val run = readGeneration(taskId, generation)?.takeIf { it.state == "running" } ?: return@write
        for ((id, state) in slotStates(run)) {
            if (state in LIVE_SLOT_STATES) settleSlot(run, id, ChatVariantOutcome(ChatVariantPhase.INTERRUPTED), at)
        }
        finishGeneration(run, "interrupted")
        finishGoalTurn(run.taskId, run.generation, "interrupted", at)
    }

    private fun SqlOperations.settleSlot(run: StoredChatGeneration, id: String, outcome: ChatVariantOutcome, at: Instant) {
        val state = outcome.phase.wire
        settleVariantBlocks(run, id, state, at)
        updateVariantPhase(run, id, state, outcome)
        val cost = budget?.settle(this, run.budgetAttempt(id), outcome.usage, at)
        putVariantUsage(run, id, outcome, cost, at)
        outcome.goalStop?.let { status ->
            execute(
                "UPDATE __android_chat_goal_turns SET stop_status=? WHERE task_id=? AND generation=? AND variant_id=? AND terminal=0",
                listOf(text(status.wire)) + run.args() + text(id),
            )
        }
        writeSlotState(run, id, state)
    }

    private fun SqlOperations.writeFact(run: StoredChatGeneration, plan: ChatGenerationPlan, state: String, at: Instant) {
        val message = generationAssistant(run)
        val fact = ChatTurnFact(
            "chat_generation:${generationId(plan.attempt, "fact", "fact")}",
            run.taskId,
            run.generation,
            state,
            run.sessionId,
            generationId(plan.attempt, "receipt", "receipt"),
            at,
        )
        val blockId = message.blockIds.firstOrNull() ?: generationId(plan.attempt, "empty", "blk")
        putFact(fact, ChatTurnIds(plan.user.id, run.assistantId, blockId))
    }

    private fun SqlOperations.requireRunning(plan: ChatGenerationPlan): StoredChatGeneration {
        val run = readGeneration(plan.attempt.taskId, plan.attempt.generation)
        return checkNotNull(
            run?.takeIf {
                it.state == "running" && it.assistantId == plan.assistantId
            },
        ) { "chat execution no longer owns this turn" }
    }

    private fun SqlOperations.requireStreaming(plan: ChatGenerationPlan, slot: ChatGenerationSlot): StoredChatGeneration {
        val run = requireRunning(plan)
        check(slotStates(run)[slot.id] == "streaming") { "variant is not streaming" }
        return run
    }

    private suspend fun <T> write(body: SqlOperations.() -> T): T = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        database().transaction {
            active.ensureActive()
            body().also { active.ensureActive() }
        }
    }
}

private val LIVE_SLOT_STATES = setOf("pending", "streaming")
private fun terminalState(states: Collection<String>) = when {
    "success" in states -> "success"
    "interrupted" in states -> "interrupted"
    "error" in states -> "error"
    else -> "cancelled"
}
