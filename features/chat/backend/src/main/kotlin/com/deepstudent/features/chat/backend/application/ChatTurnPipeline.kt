package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.api.ChatTurnEventSink
import com.deepstudent.features.chat.api.ChatTurnIds
import com.deepstudent.features.chat.api.ChatTurnPayloadDecoder
import com.deepstudent.features.chat.api.ChatTurnRequest
import com.deepstudent.features.chat.api.ChatTurnTransport
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.api.ChatTurnWritePort
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant

/** Concrete transcript state shared with the runtime checkpoint and emitted to observers. */
data class ChatTurnTranscript(
    val taskId: String,
    val generation: Long,
    val sessionId: String,
    val userId: String,
    val assistantId: String,
    val blockId: String,
    val text: String,
    val phase: ChatTurnPhase,
) {
    val checkpoint: JsonValue.Object get() = JsonValue.Object.Builder()
        .put("taskId", taskId).put("generation", generation).put("sessionId", sessionId)
        .put("userId", userId).put("assistantId", assistantId).put("blockId", blockId)
        .put("text", text).put("phase", phase.name.lowercase()).build()

    override fun toString(): String = "ChatTurnTranscript(taskId=$taskId,generation=$generation,phase=$phase)"
}

enum class ChatTurnPhase { RUNNING, COMPLETED, FAILED, CANCELLED, INTERRUPTED }

/** Observer receives committed transcript snapshots; it never owns execution or cancellation. */
fun interface ChatTurnObserver {
    fun publish(transcript: ChatTurnTranscript)
}

/**
 * App-injected identity for turns whose provider did not report usage. Returning null keeps the
 * turn out of the provider ledger (legacy no-model SSE).
 */
fun interface ChatTurnUsageAccountingPolicy {
    fun identityFor(request: ChatTurnRequest): ChatTurnUsageMetadata?
}

/**
 * Durable single-turn orchestration. Chat rows are committed before the runtime checkpoint that
 * points at them, so a crash between the two leaves recoverable shared text.
 */
class ChatTurnPipeline(
    private val transport: ChatTurnTransport,
    private val writes: ChatTurnWritePort,
    private val accounting: ChatTurnUsageAccountingPolicy = ChatTurnUsageAccountingPolicy { null },
    private val observer: ChatTurnObserver = ChatTurnObserver { },
    private val logger: Logger = NoopLogger,
    private val clock: WallClock = SystemWallClock,
) : RuntimeTaskHandler {
    private val usageNormalizer = ChatUsageNormalizer(logger)

    override suspend fun execute(context: RuntimeTaskContext, payload: JsonValue) {
        val request = ChatTurnPayloadDecoder.decode(payload, context.taskId, context.generation)
        val turn = ActiveTurn(request, ChatTurnIds.of(request.taskId, request.generation), clock.now(), logger)
        beginTurn(turn)
        try {
            publish(context, turn, ChatTurnPhase.RUNNING)
            transport.collect(request, ChatTurnEventSink { event -> consume(context, turn, event) })
            currentCoroutineContext().ensureActive()
            if (!turn.completed) throw RuntimeTaskInterruptedException()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { settleStopped(context, turn) }
            throw cancelled
        } catch (interrupted: RuntimeTaskInterruptedException) {
            withContext(NonCancellable) { settleStopped(context, turn) }
            throw interrupted
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                writes.fail(request, turn.blocks, account(turn, terminalContentRequired = true), clock.now())
                publishTerminal(context, turn, ChatTurnPhase.FAILED)
            }
            throw failure
        }

        // Once finalization starts, the committed fact wins a concurrent cancel or checkpoint failure.
        withContext(NonCancellable) {
            writes.complete(request, turn.blocks, account(turn, terminalContentRequired = false), clock.now())
            publishTerminal(context, turn, ChatTurnPhase.COMPLETED)
        }
    }

    private suspend fun beginTurn(turn: ActiveTurn) {
        val started = System.nanoTime()
        try {
            writes.begin(turn.request, turn.startedAt)
        } catch (denied: DstuException) {
            if (turn.request.budget != null) logger.budgetResult(turn.request.taskId, started, denied)
            throw denied
        }
        if (turn.request.budget != null) logger.budgetResult(turn.request.taskId, started)
    }

    private suspend fun consume(context: RuntimeTaskContext, turn: ActiveTurn, event: ChatTurnEvent) {
        currentCoroutineContext().ensureActive()
        check(!turn.completed) { "event after chat completion" }
        when (event) {
            is ChatTurnEvent.Usage -> {
                turn.usage = event.usage
                return
            }

            is ChatTurnEvent.CompiledInputEstimate -> {
                turn.compiledInput = event.tokens
                return
            }

            is ChatTurnEvent.PreparedAttachments -> {
                writes.attachPrepared(turn.request, event.records)
                return
            }

            else -> Unit
        }
        val changed = turn.reduce(checkNotNull(event.toAssistantStreamEvent()))
        if (event == ChatTurnEvent.Completed) turn.completed = true
        if (changed && event.writesVisibleBlock()) appendVisibleBlocks(context, turn)
    }

    private fun ChatTurnEvent.writesVisibleBlock(): Boolean = this is ChatTurnEvent.Text || this is ChatTurnEvent.Reasoning

    private suspend fun appendVisibleBlocks(context: RuntimeTaskContext, turn: ActiveTurn) {
        val updatedAt = maxOf(turn.startedAt, clock.now())
        val firstChunk = turn.firstChunk ?: updatedAt.also { turn.firstChunk = it }
        val blocks = turn.visibleBlocks()
        writes.append(turn.request, blocks, firstChunk, updatedAt)
        turn.blocks = blocks
        publish(context, turn, ChatTurnPhase.RUNNING)
    }

    private suspend fun settleStopped(context: RuntimeTaskContext, turn: ActiveTurn) {
        val endedAt = maxOf(turn.startedAt, clock.now())
        val phase = if (context.cancelRequested) {
            writes.cancel(turn.request, turn.blocks, account(turn, terminalContentRequired = true), endedAt)
            ChatTurnPhase.CANCELLED
        } else {
            writes.interrupt(turn.request, endedAt)
            ChatTurnPhase.INTERRUPTED
        }
        publishTerminal(context, turn, phase)
    }

    /**
     * Terminal accounting: normalize the reported usage, or estimate from the frozen heuristic when
     * the policy supplies an identity. A rejected normalization (overflow, mismatch) never reaches
     * the shared ledger and is recorded as a fixed redacted diagnostic instead.
     */
    private fun account(turn: ActiveTurn, terminalContentRequired: Boolean): ChatTurnUsage? {
        val reported = turn.usage
        if (terminalContentRequired && reported == null && turn.blocks.isEmpty()) return null
        return try {
            val metadata = accounting.identityFor(turn.request) ?: reported?.metadata ?: return null
            usageNormalizer.resolve(
                metadata,
                reported,
                { ChatUsageHeuristics.estimateTurn(turn.request, turn.blocks, turn.compiledInput) },
                turn.request.taskId,
            ).usage
        } catch (rejected: IllegalStateException) {
            logUsageRejected(turn.request)
            null
        }
    }

    private fun logUsageRejected(request: ChatTurnRequest) {
        try {
            val fields = JsonValue.Object.Builder()
                .put("owner", "features/chat/backend").put("stage", "normalize").put("outcome", "rejected").build()
            logger.log(LogRecord(LogLevel.WARN, "chat.turn.usage_rejected", taskId = request.taskId, fields = fields))
        } catch (_: Exception) { }
    }

    private suspend fun publish(context: RuntimeTaskContext, turn: ActiveTurn, phase: ChatTurnPhase) {
        val transcript = transcript(turn.request, turn.ids, turn.blocks.replyText(), phase)
        context.checkpoint(transcript.checkpoint)
        runCatching { observer.publish(transcript) }
    }

    private suspend fun publishTerminal(context: RuntimeTaskContext, turn: ActiveTurn, phase: ChatTurnPhase) {
        runCatching { publish(context, turn, phase) }
        log(turn.request, phase.name.lowercase(), turn.startedAt)
    }

    private class ActiveTurn(val request: ChatTurnRequest, val ids: ChatTurnIds, val startedAt: Instant, logger: Logger) {
        private val reducer = AssistantBlockReducer(ids.assistantId, request.generation, logger = logger)
        private var sequence = 0L
        var blocks: List<ChatTurnBlock> = emptyList()
        var firstChunk: Instant? = null
        var usage: ChatTurnUsage? = null
        var compiledInput: Long? = null
        var completed = false

        fun reduce(event: AssistantStreamEvent): Boolean {
            val result = reducer.accept(sequence, event)
            check(result is AssistantAcceptance.Applied) { "assistant stream rejected a local event" }
            sequence++
            return result.changed
        }

        fun visibleBlocks() = reducer.snapshot().visibleBlocks(ids.blockId)
    }

    private fun transcript(request: ChatTurnRequest, ids: ChatTurnIds, text: String, phase: ChatTurnPhase) = ChatTurnTranscript(
        request.taskId.value,
        request.generation,
        request.sessionId,
        ids.userId,
        ids.assistantId,
        ids.blockId,
        text,
        phase,
    )

    private fun log(request: ChatTurnRequest, outcome: String, startedAt: Instant) {
        val fields = JsonValue.Object.Builder().put("owner", "features/chat/backend")
            .put("stage", "chat.turn").put("outcome", outcome).put("database", "chat_v2")
            .put("duration_ms", Duration.between(startedAt, maxOf(startedAt, clock.now())).toMillis()).build()
        try {
            logger.log(
                LogRecord(
                    if (outcome == "failed") LogLevel.WARN else LogLevel.INFO,
                    "chat.turn.$outcome",
                    taskId = request.taskId,
                    fields = fields,
                ),
            )
        } catch (_: Exception) { }
    }
}
