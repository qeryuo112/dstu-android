package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.api.ChatTurnEventSink
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class PreparedGenerationSlot(val slot: ChatGenerationSlot, val call: ChatVariantCall?)

internal class ChatGenerationExecution(
    private val store: ChatGenerationStore,
    private val transport: ChatGenerationTransport,
    private val clock: WallClock,
    private val logger: Logger,
) {
    private val normalizer = ChatUsageNormalizer(logger)

    suspend fun prepare(plan: ChatGenerationPlan): List<PreparedGenerationSlot> {
        val slots = mutableListOf<PreparedGenerationSlot>()
        var firstError: Exception? = null
        for (slot in plan.slots) {
            currentCoroutineContext().ensureActive()
            val started = System.nanoTime()
            try {
                slots.add(PreparedGenerationSlot(slot, transport.prepare(plan, slot)))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (firstError == null) firstError = failure
                slots.add(PreparedGenerationSlot(slot, null))
                trace(plan, slot, "prepare", "rejected", started)
            }
        }
        if (slots.all { it.call == null }) throw checkNotNull(firstError)
        return slots
    }

    suspend fun run(plan: ChatGenerationPlan, item: PreparedGenerationSlot, cancelled: () -> Boolean, publish: suspend () -> Unit) {
        val start = System.nanoTime()
        val call = item.call
        val slot = item.slot
        val stream = VariantStream(plan, slot, logger)
        val outcome = when {
            cancelled() -> ChatVariantOutcome(ChatVariantPhase.CANCELLED)
            call == null -> ChatVariantOutcome(ChatVariantPhase.ERROR)
            else -> pull(plan, slot, call, stream, cancelled, publish)
        }
        withContext(NonCancellable) {
            store.settle(plan, slot, outcome, clock.now())
            trace(plan, slot, "settle", outcome.phase.wire, start)
            publish()
        }
    }

    private suspend fun pull(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        call: ChatVariantCall,
        stream: VariantStream,
        cancelled: () -> Boolean,
        publish: suspend () -> Unit,
    ): ChatVariantOutcome {
        var started = false
        return try {
            store.start(plan, slot, clock.now())
            started = true
            publish()
            val metadata = call.stream.collect(
                ChatTurnEventSink { event ->
                    currentCoroutineContext().ensureActive()
                    if (stream.consume(event)) {
                        store.append(plan, slot, stream.blocks, clock.now())
                        publish()
                    }
                },
            )
            currentCoroutineContext().ensureActive()
            if (!stream.completed) throw RuntimeTaskInterruptedException()
            ChatVariantOutcome(ChatVariantPhase.SUCCESS, account(plan, call, stream, true), metadata)
        } catch (cancel: CancellationException) {
            val phase = if (cancelled()) ChatVariantPhase.CANCELLED else ChatVariantPhase.INTERRUPTED
            ChatVariantOutcome(phase, account(plan, call, stream, false))
        } catch (interrupted: RuntimeTaskInterruptedException) {
            ChatVariantOutcome(ChatVariantPhase.INTERRUPTED, account(plan, call, stream, false))
        } catch (failure: Exception) {
            if (!started) trace(plan, slot, "admit", "rejected", System.nanoTime())
            ChatVariantOutcome(ChatVariantPhase.ERROR, account(plan, call, stream, false))
        }
    }

    private fun account(plan: ChatGenerationPlan, call: ChatVariantCall, stream: VariantStream, complete: Boolean): ChatTurnUsage? {
        if (!complete && stream.usage == null && stream.blocks.isEmpty()) return null
        return runCatching {
            normalizer.resolve(call.usage, stream.usage, {
                ChatUsageEstimate(
                    call.inputTokens,
                    stream.blocks.groupBy { it.kind }.values.sumOf { blocks ->
                        ChatUsageHeuristics.estimateTokens(blocks.joinToString("") { it.text })
                    },
                )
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

private class VariantStream(plan: ChatGenerationPlan, slot: ChatGenerationSlot, logger: Logger) {
    private val attemptId = stableId(plan.attempt.taskId, plan.attempt.generation, slot.id).toString()
    private val reducer = AssistantBlockReducer(attemptId, plan.attempt.generation, logger = logger)
    private var sequence = 0L
    var completed = false
        private set
    var usage: ChatTurnUsage? = null
        private set
    val blocks: List<ChatTurnBlock> get() = reducer.snapshot().visibleBlocks()

    fun consume(event: ChatTurnEvent): Boolean {
        check(!completed) { "event after variant completion" }
        if (event is ChatTurnEvent.Usage) usage = event.usage
        val normalized = event.toAssistantStreamEvent() ?: return false
        val result = reducer.accept(sequence++, normalized)
        check(result is AssistantAcceptance.Applied) { "variant stream rejected a local event" }
        completed = event == ChatTurnEvent.Completed
        return result.changed && (event is ChatTurnEvent.Text || event is ChatTurnEvent.Reasoning)
    }
}
