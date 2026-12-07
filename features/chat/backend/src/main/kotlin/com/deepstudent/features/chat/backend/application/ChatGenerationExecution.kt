package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.ChatTurnEventSink
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class PreparedGenerationSlot(val slot: ChatGenerationSlot, val call: ChatVariantCall?)
internal class PreparedGeneration(val plan: ChatGenerationPlan, val slots: List<PreparedGenerationSlot>)

internal class ChatGenerationExecution(
    private val store: ChatGenerationStore,
    private val transport: ChatGenerationTransport,
    private val clock: WallClock,
    private val logger: Logger,
) {
    private val normalizer = ChatUsageNormalizer(logger)

    suspend fun prepare(plan: ChatGenerationPlan): PreparedGeneration {
        val slots = mutableListOf<PreparedGenerationSlot>()
        var effective = plan
        var firstError: Exception? = null
        for (slot in plan.slots) {
            currentCoroutineContext().ensureActive()
            val started = System.nanoTime()
            try {
                val call = transport.prepareWithCompaction(effective, slot) { receipt ->
                    effective = effective.afterCompaction(receipt)
                }
                slots.add(PreparedGenerationSlot(slot, call))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (firstError == null) firstError = failure
                slots.add(PreparedGenerationSlot(slot, null))
                trace(effective, slot, "prepare", "rejected", started)
            }
        }
        if (slots.all { it.call == null }) throw checkNotNull(firstError)
        return PreparedGeneration(effective, slots)
    }

    suspend fun run(plan: ChatGenerationPlan, item: PreparedGenerationSlot, owner: ChatGenerationOwner) {
        val start = System.nanoTime()
        val call = item.call
        val slot = item.slot
        val outcome = when {
            owner.cancelled() -> ChatVariantOutcome(ChatVariantPhase.CANCELLED)
            call == null -> ChatVariantOutcome(ChatVariantPhase.ERROR)
            else -> pull(plan, slot, call, owner)
        }
        withContext(NonCancellable) {
            store.settle(plan, slot, outcome, clock.now())
            trace(plan, slot, "settle", outcome.phase.wire, start)
            owner.publish()
        }
    }

    private suspend fun pull(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        call: ChatVariantCall,
        owner: ChatGenerationOwner,
    ): ChatVariantOutcome {
        val stream = VariantStream(plan, slot, logger)
        val observed = ObservedModelUsage(normalizer, call.usage, plan.attempt.taskId)
        val scope = ChatGenerationRunScope(owner, plan, slot, store, clock, stream, observed)
        fun accounted(complete: Boolean) = observed.total ?: account(plan, call, stream, complete)

        var started = false
        return try {
            store.start(plan, slot, clock.now())
            started = true
            owner.publish()
            val metadata = collectVariantStream(plan, slot, call.stream, scope, stream, owner)
            ChatVariantOutcome(ChatVariantPhase.SUCCESS, accounted(true), metadata)
        } catch (cancel: CancellationException) {
            val phase = if (owner.cancelled()) ChatVariantPhase.CANCELLED else ChatVariantPhase.INTERRUPTED
            ChatVariantOutcome(phase, accounted(false))
        } catch (interrupted: RuntimeTaskInterruptedException) {
            ChatVariantOutcome(ChatVariantPhase.INTERRUPTED, accounted(false))
        } catch (failure: Exception) {
            if (!started) trace(plan, slot, "admit", "rejected", System.nanoTime())
            ChatVariantOutcome(
                ChatVariantPhase.ERROR,
                accounted(false),
                goalStop = com.deepstudent.features.chat.backend.goal.ChatGoalFailures.stop(failure),
            )
        }
    }

    private suspend fun collectVariantStream(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        prepared: PreparedChatGeneration,
        scope: ChatGenerationRunScope,
        stream: VariantStream,
        owner: ChatGenerationOwner,
    ): JsonValue.Object? {
        val metadata = prepared.collect(
            scope,
            ChatTurnEventSink { event ->
                currentCoroutineContext().ensureActive()
                if (stream.consume(event)) {
                    store.append(plan, slot, stream.blocks, clock.now())
                    owner.publish()
                }
            },
        )
        currentCoroutineContext().ensureActive()
        if (!stream.completed) throw RuntimeTaskInterruptedException()
        return metadata
    }

    private fun account(plan: ChatGenerationPlan, call: ChatVariantCall, stream: VariantStream, complete: Boolean): ChatTurnUsage? {
        if (!complete && stream.usage == null && stream.blocks.isEmpty()) return null
        return runCatching {
            normalizer.resolve(call.usage, stream.usage, {
                ChatUsageEstimate(call.inputTokens, stream.outputEstimate())
            }, plan.attempt.taskId).usage
        }.getOrNull()
    }

    private fun trace(plan: ChatGenerationPlan, slot: ChatGenerationSlot, stage: String, outcome: String, started: Long) {
        val fields = JsonValue.Object.Builder().put("owner", "chat/generation").put("variantId", slot.id)
            .put("stage", stage).put("outcome", outcome)
            .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0).build()
        runCatching { logger.log(LogRecord(LogLevel.INFO, "chat.variant.$stage", taskId = plan.attempt.taskId, fields = fields)) }
    }
}
