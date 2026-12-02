package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.api.ChatUsageAccounting
import com.deepstudent.features.chat.api.ChatUsageSource
import com.deepstudent.features.chat.backend.application.tools.ToolRoundResult
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderUsage
import com.deepstudent.services.runtime.api.RuntimeRecordKey
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import java.util.UUID

internal class ChatGenerationOwner(
    val taskContext: RuntimeTaskContext,
    val approvalLane: Mutex,
    val cancelled: () -> Boolean,
    val publish: suspend () -> Unit,
)

class ChatGenerationRunScope internal constructor(
    private val owner: ChatGenerationOwner,
    private val plan: ChatGenerationPlan,
    private val slot: ChatGenerationSlot,
    private val store: ChatGenerationStore,
    private val clock: WallClock,
    private val stream: VariantStream,
    private val usage: ObservedModelUsage,
) {
    private var requestCount = 0

    val taskContext: RuntimeTaskContext get() = owner.taskContext
    val approvalLane: Mutex get() = owner.approvalLane
    val variantId: String get() = slot.id

    /** Called before each model request; [ChatGenerationStore.start] reserved the first. */
    suspend fun reserveContinuation(history: List<ProviderMessage>) {
        requireLive()
        if (requestCount > 0) store.reserveContinuation(plan, slot, usage.total, clock.now())
        stream.beginRound(requestCount)
        requestCount++
    }

    fun observeRequest(inputTokens: Long, reported: ChatTurnUsage?, hasOutput: Boolean = true) {
        usage.observe(inputTokens, reported, if (hasOutput) stream.outputEstimate() else 0)
    }

    suspend fun reserveToolBatch(count: Int) {
        requireLive()
        store.reserveToolBatch(plan, slot, count, clock.now())
    }

    suspend fun reservePtcAllowance(maxCalls: Int, maxWallMillis: Long): Long {
        requireLive()
        return store.reservePtcAllowance(plan, slot, maxCalls, maxWallMillis, clock.now())
    }

    suspend fun reserveSubagentAllowance(maxTokens: ULong, maxWorkerMillis: Long): ChatSubagentAllowance {
        requireLive()
        val request = ChatSubagentAllowanceRequest(maxTokens, maxWorkerMillis)
        return store.reserveSubagentAllowance(plan, slot, request, usage.total, clock.now())
    }

    fun observeSubagentUsage(runId: String, inputEstimate: Long, outputEstimate: Long, reported: ProviderUsage?) {
        usage.observeSubagentUsage(runId, inputEstimate, outputEstimate, reported)
    }

    suspend fun publishToolBatch(round: Int, results: List<ToolRoundResult>) {
        requireLive()
        val blocks = results.mapIndexed { index, result ->
            val declaration = result.declaration
            ChatGenerationToolBlock(
                id = toolBlockId(plan, slot, round, index),
                callId = declaration.callId,
                name = declaration.name,
                input = declaration.arguments,
                output = result.payload,
                error = result.error,
            )
        }
        store.publishToolBatch(plan, slot, blocks, clock.now())
        owner.publish()
    }

    private suspend fun requireLive() {
        currentCoroutineContext().ensureActive()
        if (owner.cancelled()) throw CancellationException("chat generation cancelled")
        owner.taskContext.renewLease()
    }
}

class ChatGenerationToolBlock(
    val id: String,
    val callId: String,
    val name: String,
    val input: JsonValue.Object?,
    val output: JsonValue,
    val error: String?,
)

internal class ObservedModelUsage(
    private val normalizer: ChatUsageNormalizer,
    private val identity: ChatTurnUsageMetadata,
    private val taskId: TaskId,
) {
    private val absorbedSubagentRuns = mutableSetOf<String>()

    var total: ChatTurnUsage? = null
        private set

    fun observe(input: Long, reported: ChatTurnUsage?, output: Long) {
        val measured = normalizer.resolve(identity, reported, { ChatUsageEstimate(input, output) }, taskId).usage
        total = total?.plusRequest(measured) ?: measured
    }

    fun observeSubagentUsage(runId: String, inputEstimate: Long, outputEstimate: Long, reported: ProviderUsage?) {
        RuntimeRecordKey.parse(runId)
        if (runId in absorbedSubagentRuns) return
        val measured = reported?.let {
            ChatTurnUsage(
                metadata = identity,
                promptTokens = it.inputTokens,
                completionTokens = it.outputTokens,
                totalTokens = it.totalTokens,
                reasoningTokens = it.reasoningTokens,
                cachedTokens = it.cachedInputTokens,
                cacheWriteTokens = it.cacheWriteInputTokens,
            )
        }
        observe(inputEstimate, measured, outputEstimate)
        absorbedSubagentRuns.add(runId)
    }

    private fun ChatTurnUsage.plusRequest(next: ChatTurnUsage) = ChatTurnUsage(
        metadata = metadata,
        promptTokens = promptTokens.plusKnown(next.promptTokens),
        completionTokens = completionTokens.plusKnown(next.completionTokens),
        totalTokens = totalTokens.plusKnown(next.totalTokens),
        reasoningTokens = reasoningTokens.plusKnown(next.reasoningTokens),
        cachedTokens = cachedTokens.plusKnown(next.cachedTokens),
        cacheWriteTokens = cacheWriteTokens.plusKnown(next.cacheWriteTokens),
        accounting = ChatUsageAccounting(if (accounting.source == next.accounting.source) accounting.source else ChatUsageSource.MIXED),
    )

    private fun Long?.plusKnown(other: Long?): Long? = if (this == null || other == null) null else Math.addExact(this, other)
}

internal class VariantStream(plan: ChatGenerationPlan, slot: ChatGenerationSlot, logger: Logger) {
    private val taskId = plan.attempt.taskId
    private val generation = plan.attempt.generation
    private val variant = slot.id
    private val messageId = plan.assistantId
    private val blockLimits = AssistantBlockLimits()
    private val logger = logger
    private var reducer = reducerFor(0)
    private var sequence = 0L
    private var round = 0
    private var contentChars = 0L
    private var thinkingChars = 0L

    var completed = false
        private set
    var usage: ChatTurnUsage? = null
        private set
    val blocks: List<ChatTurnBlock> get() = reducer.snapshot().visibleBlocks()

    fun beginRound(index: Int) {
        check(index >= 0) { "invalid chat model round" }
        if (index == 0) return
        check(index == round + 1) { "chat model rounds must be consecutive" }
        round = index
        sequence = 0L
        reducer = reducerFor(index)
    }

    fun outputEstimate(): Long = blocks.groupBy { it.kind }.values.sumOf { blocks ->
        ChatUsageHeuristics.estimateTokens(blocks.joinToString("") { it.text })
    }

    fun consume(event: ChatTurnEvent): Boolean {
        check(!completed) { "event after variant completion" }
        if (event is ChatTurnEvent.Usage) usage = event.usage
        val normalized = event.toAssistantStreamEvent() ?: return false
        when (normalized) {
            is AssistantStreamEvent.Text -> contentChars = Math.addExact(contentChars, normalized.delta.length.toLong())
            is AssistantStreamEvent.Reasoning -> thinkingChars = Math.addExact(thinkingChars, normalized.delta.length.toLong())
            else -> Unit
        }
        check(contentChars <= blockLimits.maxContentChars && thinkingChars <= blockLimits.maxThinkingChars) {
            "chat variant visible block limit exceeded"
        }
        val result = reducer.accept(sequence++, normalized)
        check(result is AssistantAcceptance.Applied) { "variant stream rejected a local event" }
        completed = event == ChatTurnEvent.Completed
        return result.changed && (event is ChatTurnEvent.Text || event is ChatTurnEvent.Reasoning)
    }

    private fun reducerFor(round: Int) = AssistantBlockReducer(
        if (round == 0) stableId(taskId, generation, variant).toString() else "$messageId:$taskId:$generation:$variant:$round",
        generation,
        limits = blockLimits,
        logger = logger,
    )
}

private fun toolBlockId(plan: ChatGenerationPlan, slot: ChatGenerationSlot, round: Int, ordinal: Int): String =
    "blk_" + UUID.nameUUIDFromBytes(
        "${plan.attempt.taskId.value}:${plan.attempt.generation}:${slot.id}:$round:$ordinal:tool".encodeToByteArray(),
    )
