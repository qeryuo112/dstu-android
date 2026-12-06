package com.deepstudent.features.chat.backend.application.tools

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.backend.application.AssistantBlockLimits
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderNativeMessage
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamResult
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.api.ToolSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Collections

/** Bounds for one tool loop: model requests, declared calls across the turn and execution width. */
data class ToolLoopLimits(val maxModelRequests: Int = 16, val maxCalls: Int = 200, val parallelism: Int = 4) {
    init {
        require(maxModelRequests in 1..64) { "invalid tool loop request limit" }
        require(maxCalls in 0..200) { "invalid tool loop call limit" }
        require(parallelism in 1..4) { "invalid tool loop parallelism" }
    }
}

/** One host-trusted turn. [advertisedNames] is the model-visible tool catalog, never model output. */
data class ToolLoopTurn(
    val session: ToolSession,
    val messageId: String,
    val generation: Long,
    val advertisedNames: Set<String>,
    val taskId: TaskId? = null,
) {
    init {
        require(messageId.isNotBlank()) { "invalid tool loop message id" }
        require(generation > 0) { "invalid tool loop generation" }
        require(advertisedNames.all { ToolDescriptor.NAME_PATTERN.matches(it) }) { "invalid advertised tool name" }
    }
}

/** One model request over the accumulated history; the adapter owns transport, this port does not. */
fun interface ToolLoopModel {
    suspend fun request(history: List<ProviderMessage>, events: ProviderEventSink): ProviderResult<ProviderStreamResult>
}

enum class ToolLoopFailure {
    MODEL_REQUEST_LIMIT,
    TOOL_CALL_LIMIT,
    INVALID_TOOL_STREAM,
    DUPLICATE_CALL_ID,
    TOOL_IDENTITY_CONFLICT,
    MODEL_INCOMPLETE,
    PROVIDER_FAILURE,
}

sealed interface ToolLoopOutcome {
    data class Completed(val finalRound: ToolModelRoundOutput, val localGoalTools: Boolean = false) : ToolLoopOutcome

    data class Failed(val reason: ToolLoopFailure, val providerCode: ProviderFailureCode? = null) : ToolLoopOutcome
}

/**
 * Bounded tool continuation over one trusted turn.
 *
 * Each model request is read by a fresh [ToolModelRoundCollector] sharing the turn identity. Only a
 * `TOOL_CALL` completion with fully assembled declarations is executed, through the injected
 * [ToolDispatchPort]; results are packed in declaration order and become provider history for the
 * next request. A fatal collector code, an exceeded budget, a duplicate declaration or a provider
 * failure ends the turn with a stable [ToolLoopFailure] and never starts another request.
 * Parent cancellation and an explicit provider cancellation always surface as
 * [CancellationException]. One instance owns one [OrderedToolRound], so concurrent turns share the
 * resource locks while their per-run state stays private.
 */
class ToolLoop(
    private val dispatch: ToolDispatchPort,
    private val artifacts: ToolArtifactSink,
    private val limits: ToolLoopLimits = ToolLoopLimits(),
    private val logger: Logger = NoopLogger,
) {
    private val round = OrderedToolRound(limits.parallelism)

    suspend fun run(
        turn: ToolLoopTurn,
        model: ToolLoopModel,
        history: List<ProviderMessage>,
        hooks: ToolLoopRoundHooks? = null,
    ): ToolLoopOutcome {
        currentCoroutineContext().ensureActive()
        val state = TurnState(history.toMutableList(), initialCallIds(history))
        val advertised = turn.advertisedNames.toSet()
        var roundIndex = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (state.requests >= limits.maxModelRequests) return failed(turn, ToolLoopFailure.MODEL_REQUEST_LIMIT, roundIndex)
            state.requests++
            when (val requested = requestRound(turn, model, state, hooks)) {
                is RoundResult.Fatal -> return requested.outcome

                is RoundResult.Ready -> {
                    evaluateRound(turn, requested.output, roundIndex, state.localGoalTools)?.let { return it }
                    processToolRound(turn, requested.output, state, advertised, roundIndex, hooks)?.let { return it }
                }
            }
            roundIndex++
        }
    }

    /** One model request: feeds the collector, maps failures and freezes the round. */
    private suspend fun requestRound(turn: ToolLoopTurn, model: ToolLoopModel, state: TurnState, hooks: ToolLoopRoundHooks?): RoundResult {
        val history = Collections.unmodifiableList(ArrayList(state.history))
        hooks?.beforeRequest?.invoke(history)
        currentCoroutineContext().ensureActive()
        val stageStarted = System.nanoTime()
        val intake = RoundEventIntake(ToolModelRoundCollector(turn.messageId, turn.generation))
        var thrown: Throwable? = null
        val requested = try {
            model.request(history, intake)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            thrown = failure
            null
        }
        currentCoroutineContext().ensureActive()
        throwIfProviderCancelled(requested)
        val output = finishRound(requested, intake) { failure -> thrown = failure }
        val fatal = intake.failure ?: (thrown as? ToolModelRoundException)
        log(turn, "model", state.requests - 1, output?.calls?.size ?: 0, outcomeLabel(requested, output, fatal), stageStarted)
        return roundResult(requested, output, fatal)
    }

    private fun roundResult(
        requested: ProviderResult<ProviderStreamResult>?,
        output: ToolModelRoundOutput?,
        fatal: ToolModelRoundException?,
    ): RoundResult {
        if (fatal != null) return RoundResult.Fatal(ToolLoopOutcome.Failed(fatal.toLoopFailure()))
        if (requested is ProviderResult.Failure) {
            return RoundResult.Fatal(ToolLoopOutcome.Failed(ToolLoopFailure.PROVIDER_FAILURE, requested.failure.code))
        }
        return if (output != null) {
            RoundResult.Ready(output)
        } else {
            RoundResult.Fatal(ToolLoopOutcome.Failed(ToolLoopFailure.PROVIDER_FAILURE, ProviderFailureCode.INTERNAL))
        }
    }

    private fun outcomeLabel(
        requested: ProviderResult<ProviderStreamResult>?,
        output: ToolModelRoundOutput?,
        fatal: ToolModelRoundException?,
    ): String = fatal?.code?.name ?: outcomeName(requested, output)

    private fun throwIfProviderCancelled(requested: ProviderResult<ProviderStreamResult>?) {
        val cancelled = requested is ProviderResult.Cancelled ||
            (requested is ProviderResult.Failure && requested.failure.code == ProviderFailureCode.CANCELLED)
        if (cancelled) throw CancellationException("tool loop model cancelled")
    }

    private fun finishRound(
        requested: ProviderResult<ProviderStreamResult>?,
        intake: RoundEventIntake,
        recordFailure: (ToolModelRoundException) -> Unit,
    ): ToolModelRoundOutput? {
        val success = requested as? ProviderResult.Success ?: return null
        return try {
            intake.collector.finish(success.value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ToolModelRoundException) {
            recordFailure(failure)
            null
        }
    }

    private fun outcomeName(requested: ProviderResult<ProviderStreamResult>?, output: ToolModelRoundOutput?): String = when {
        output != null -> output.result.stopReason.name
        requested is ProviderResult.Failure -> requested.failure.code.name
        else -> "none"
    }

    private fun evaluateRound(
        turn: ToolLoopTurn,
        output: ToolModelRoundOutput,
        roundIndex: Int,
        localGoalTools: Boolean,
    ): ToolLoopOutcome? {
        val startedAt = System.nanoTime()
        val outcome = when (output.result.stopReason) {
            ProviderStopReason.STOP -> ToolLoopOutcome.Completed(output, localGoalTools)

            ProviderStopReason.TOOL_CALL ->
                if (output.calls.isEmpty()) ToolLoopOutcome.Failed(ToolLoopFailure.INVALID_TOOL_STREAM) else null

            else -> ToolLoopOutcome.Failed(ToolLoopFailure.MODEL_INCOMPLETE)
        }
        if (outcome != null) log(turn, "finish", roundIndex, output.calls.size, outcome.describe(), startedAt)
        return outcome
    }

    /**
     * Executes one `TOOL_CALL` batch: budget and duplicate pre-checks, per-slot preparation, the
     * ordered round and in-order materialization. Null means the messages were appended and the
     * loop continues with the next request.
     */
    private suspend fun processToolRound(
        turn: ToolLoopTurn,
        output: ToolModelRoundOutput,
        state: TurnState,
        advertised: Set<String>,
        roundIndex: Int,
        hooks: ToolLoopRoundHooks?,
    ): ToolLoopOutcome? {
        val calls = output.calls
        state.localGoalTools = state.localGoalTools || calls.any { it.name in com.deepstudent.features.chat.backend.goal.LOCAL_GOAL_TOOLS }
        if (calls.size > AssistantBlockLimits().maxTools || calls.size > limits.maxCalls - state.declaredCalls) {
            return failed(turn, ToolLoopFailure.TOOL_CALL_LIMIT, roundIndex)
        }
        val seen = HashSet<String>()
        for (declaration in calls) {
            if (!seen.add(declaration.callId) || !state.usedCallIds.add(declaration.callId)) {
                return failed(turn, ToolLoopFailure.DUPLICATE_CALL_ID, roundIndex)
            }
        }
        hooks?.beforeToolBatch?.invoke(calls.size)
        currentCoroutineContext().ensureActive()
        state.declaredCalls += calls.size
        val slots = prepareSlots(turn, calls, advertised)
        val outcomes = runSlots(turn, slots, roundIndex)
        val results = outcomes.mapIndexed { index, outcome ->
            ToolRoundResults.materialize(calls[index], outcome, artifacts)
        }
        currentCoroutineContext().ensureActive()
        val durable = results.filterNot { it.declaration.name in com.deepstudent.features.chat.backend.goal.LOCAL_GOAL_TOOLS }
        if (durable.isNotEmpty()) hooks?.publishToolBatch?.invoke(roundIndex, Collections.unmodifiableList(durable))
        currentCoroutineContext().ensureActive()
        appendRoundMessages(turn, state, output, calls, results, roundIndex)
        return null
    }

    private fun prepareSlots(turn: ToolLoopTurn, calls: List<ModelToolDeclaration>, advertised: Set<String>): List<ToolSlot> =
        calls.map { declaration ->
            when {
                declaration.arguments == null -> ToolSlot.Failure(ToolRoundResults.ARGUMENTS_INVALID)

                declaration.name !in advertised -> ToolSlot.Failure(ToolRoundResults.TOOL_NOT_ADVERTISED)

                else -> when (
                    val preparation = dispatch.prepare(
                        turn.session,
                        ToolInvocation(declaration.callId, declaration.name, declaration.arguments),
                    )
                ) {
                    is ToolPreparation.Rejected -> ToolSlot.Failure(ToolRoundResults.sanitizeCode(preparation.code))
                    is ToolPreparation.Ready -> ToolSlot.ready(preparation.call)
                }
            }
        }

    private suspend fun runSlots(turn: ToolLoopTurn, slots: List<ToolSlot>, roundIndex: Int): List<ToolCallOutcome> {
        currentCoroutineContext().ensureActive()
        val startedAt = System.nanoTime()
        val outcomes = round.run(slots.map { slot -> ToolRoundWork(slot.access, slot.resourceKey) { executeSlot(slot) } })
        log(turn, "dispatch", roundIndex, slots.size, "executed", startedAt)
        return outcomes
    }

    private suspend fun executeSlot(slot: ToolSlot): ToolCallOutcome = when (slot) {
        is ToolSlot.Failure -> ToolCallOutcome.Failure(slot.code)

        is ToolSlot.Executable -> {
            currentCoroutineContext().ensureActive()
            try {
                when (val result = dispatch.execute(slot.call)) {
                    is ToolDispatchResult.Success -> ToolCallOutcome.Success(result.output)
                    is ToolDispatchResult.Failure -> ToolCallOutcome.Failure(ToolRoundResults.sanitizeCode(result.code))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ToolCallOutcome.Failure(ToolRoundResults.EXECUTION_FAILED)
            }
        }
    }

    private fun appendRoundMessages(
        turn: ToolLoopTurn,
        state: TurnState,
        output: ToolModelRoundOutput,
        calls: List<ModelToolDeclaration>,
        results: List<ToolRoundResult>,
        roundIndex: Int,
    ) {
        state.history += ProviderMessage(
            ProviderRole.ASSISTANT,
            output.text,
            toolCallsJson = ToolRoundResults.assistantToolCalls(calls),
            reasoningContent = output.reasoning,
            nativeContent = output.result.nativeHistory?.let { ProviderNativeMessage(state = it) },
        )
        for (result in results) {
            val declaration = result.declaration
            state.history += ProviderMessage(ProviderRole.TOOL, result.wireText, name = declaration.name, toolCallId = declaration.callId)
        }
        log(turn, "finish", roundIndex, calls.size, "ok", System.nanoTime())
    }

    private fun failed(turn: ToolLoopTurn, reason: ToolLoopFailure, roundIndex: Int): ToolLoopOutcome {
        log(turn, "finish", roundIndex, 0, reason.name, System.nanoTime())
        return ToolLoopOutcome.Failed(reason)
    }

    private fun log(turn: ToolLoopTurn, stage: String, round: Int, declarations: Int, outcome: String, startedAt: Long) {
        runCatching {
            val fields = JsonValue.Object.Builder()
                .put("stage", JsonValue.text(stage))
                .put("round", JsonValue.integer(round.toLong()))
                .put("declarations", JsonValue.integer(declarations.toLong()))
                .put("outcome", JsonValue.text(outcome))
                .put("duration_ms", JsonValue.integer(ClockChecks.monotonicElapsedMillis(startedAt, System.nanoTime()) ?: 0L))
                .build()
            logger.log(LogRecord(LogLevel.INFO, "chat.tool_loop", taskId = turn.taskId, fields = fields))
        }
    }

    private fun initialCallIds(history: List<ProviderMessage>): HashSet<String> = HashSet<String>().apply {
        history.forEach { message -> message.toolCallId?.takeIf(String::isNotBlank)?.let(::add) }
    }

    private fun ToolLoopOutcome.describe(): String = when (this) {
        is ToolLoopOutcome.Completed -> "completed"
        is ToolLoopOutcome.Failed -> reason.name
    }

    private sealed interface RoundResult {
        data class Ready(val output: ToolModelRoundOutput) : RoundResult
        data class Fatal(val outcome: ToolLoopOutcome) : RoundResult
    }
}

/** Per-run accumulator: request count, packed history, seen ids and declared call budget. */
private class TurnState(val history: MutableList<ProviderMessage>, val usedCallIds: HashSet<String>) {
    var requests = 0
    var declaredCalls = 0
    var localGoalTools = false
}
