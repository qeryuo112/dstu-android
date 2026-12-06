package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.MainChatModel
import com.deepstudent.app.runtime.MainProviderReplyHistory
import com.deepstudent.app.runtime.MainProviderTurn
import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.app.runtime.subagent.MainSubagentTurnSource
import com.deepstudent.app.runtime.toChatBlockEvent
import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.api.ChatTurnEventSink
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationRunScope
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.chat.backend.application.tools.ToolLoopFailure
import com.deepstudent.features.chat.backend.application.tools.ToolLoopModel
import com.deepstudent.features.chat.backend.application.tools.ToolLoopOutcome
import com.deepstudent.features.chat.backend.application.tools.ToolLoopRoundHooks
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderException
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamResult
import com.deepstudent.services.providers.api.ProviderTool
import com.deepstudent.services.providers.api.ProviderUsage
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class MainProviderToolRound(
    private val loop: S318ProviderToolLoop,
    private val tools: MainRuntimeTools,
    val source: MainChatTurnSource = MainChatTurnSource { _, _ -> MainChatTurnFeatures.EMPTY },
    private val subagents: MainSubagentTurnSource? = null,
) {
    suspend fun captureFeatures(plan: ChatGenerationPlan, slot: ChatGenerationSlot, approved: MainChatModel): MainChatTurnFeatures {
        val base = source.capture(plan, slot)
        return subagents?.append(base, plan, slot, approved) ?: base
    }

    fun advertisedTools(model: MainChatModel, scopedTools: List<MainScopedChatTool>): List<ProviderTool> {
        if (!model.selection.runtime.capabilities.tools) return emptyList()
        return loop.advertisedTools(model.selection) + scopedTools.map { tool ->
            val descriptor = tool.descriptor
            ProviderTool(descriptor.name, descriptor.description, descriptor.input.json.literal())
        }
    }

    suspend fun collect(
        turn: MainProviderTurn,
        model: MainChatModel,
        messages: List<ProviderMessage>,
        estimatedInput: Long,
        identity: ChatTurnUsageMetadata,
        scope: ChatGenerationRunScope,
        sink: ChatTurnEventSink,
    ): JsonValue.Object? {
        val context = scope.taskContext
        val messageId = "msg_" + Digests.sha256HexUtf8("${context.taskId.value}\u0000${context.generation}\u0000${scope.variantId}")
        val prepared = PreparedProviderToolTurn(turn.selection, turn.sessionId, messageId, messages, turn.tools)
        val session = tools.chatTurn(context, scope.approvalLane).chat
        val rounds = LiveToolRequests(scope, sink, identity, ContinuationInput(model, messages.size, estimatedInput))
        val hooks = ToolLoopRoundHooks(rounds::beforeRequest, scope::reserveToolBatch, scope::publishToolBatch)
        val advertised = turn.context.features.scopedTools.filter { tool -> turn.tools.any { it.name == tool.descriptor.name } }
        return tools.registerChatTools(session, scope, advertised).use {
            when (val outcome = loop.run(prepared, session, context, hooks, rounds::observe)) {
                is ToolLoopOutcome.Completed -> {
                    sink.emit(ChatTurnEvent.Completed)
                    rounds.metadata.takeUnless { outcome.localGoalTools }
                }

                is ToolLoopOutcome.Failed -> outcome.reject()
            }
        }
    }
}

private class ContinuationInput(private val model: MainChatModel, private val initialSize: Int, private val initialEstimate: Long) {
    suspend fun estimate(history: List<ProviderMessage>): Long {
        check(history.size >= initialSize && initialEstimate >= 0) { "invalid continuation input" }
        var total = initialEstimate
        for (index in initialSize until history.size) {
            total = Math.addExact(total, FRAMING_TOKENS_PER_MESSAGE)
            for (field in history[index].replayFields()) {
                currentCoroutineContext().ensureActive()
                val count = model.counter.tokens(field)
                check(count >= 0) { "negative continuation token count" }
                total = Math.addExact(total, count.toLong())
            }
        }
        if (total > model.inputBudget) throw ProviderException(ProviderFailure(ProviderFailureCode.CONTEXT_WINDOW_EXCEEDED))
        return total
    }

    private fun ProviderMessage.replayFields(): List<String> = listOfNotNull(
        role.wireName,
        text,
        name,
        toolCallId,
        toolCallsJson,
        reasoningContent,
        responses?.contentPartsJson,
        responses?.reasoningItemJson,
        responses?.reasoningItemsJson,
        responses?.webSearchItemsJson,
        nativeContent?.state?.payloadJson,
    )

    private companion object {
        const val FRAMING_TOKENS_PER_MESSAGE = 4L
    }
}

private class LiveToolRequests(
    private val scope: ChatGenerationRunScope,
    private val sink: ChatTurnEventSink,
    private val identity: ChatTurnUsageMetadata,
    private val input: ContinuationInput,
) {
    private var estimatedInput = 0L
    var metadata: JsonValue.Object? = null
        private set

    suspend fun beforeRequest(history: List<ProviderMessage>) {
        val estimate = input.estimate(history)
        scope.reserveContinuation(history)
        estimatedInput = estimate
    }

    fun observe(model: ToolLoopModel) = ToolLoopModel { history, collector -> request(model, history, collector) }

    private suspend fun request(
        model: ToolLoopModel,
        history: List<ProviderMessage>,
        collector: ProviderEventSink,
    ): ProviderResult<ProviderStreamResult> {
        val frames = ToolRequestFrames(sink)
        val result = try {
            model.request(history, ProviderEventSink { event -> frames.accept(event, collector) })
        } catch (failure: Exception) {
            accountIncomplete(frames)?.let(failure::addSuppressed)
            throw failure
        }
        when (result) {
            is ProviderResult.Success -> {
                account(frames, result.value)
                metadata = frames.reply.metadata(result.value.nativeHistory)
            }

            is ProviderResult.Failure, ProviderResult.Cancelled -> accountIncomplete(frames)
        }
        return result
    }

    private fun accountIncomplete(frames: ToolRequestFrames): Exception? = try {
        account(frames, null)
        null
    } catch (failure: Exception) {
        failure
    }

    private fun account(frames: ToolRequestFrames, result: ProviderStreamResult?) {
        if (result != null || frames.responded) {
            scope.observeRequest(estimatedInput, frames.usage(identity, result?.usage), frames.hasVisibleOutput)
        }
    }
}

private class ToolRequestFrames(sink: ChatTurnEventSink) {
    val reply = MainProviderReplyHistory()
    var responded = false
        private set
    var hasVisibleOutput = false
        private set
    private var latestUsage: ProviderUsage? = null
    private var completedUsage: ProviderUsage? = null
    private val projection = ProviderEventSink { event ->
        when (event) {
            is ProviderStreamEvent.TextDelta, is ProviderStreamEvent.ReasoningDelta -> {
                val projected = checkNotNull(event.toChatBlockEvent())
                hasVisibleOutput = true
                sink.emit(projected)
            }

            is ProviderStreamEvent.UsageReported -> latestUsage = event.usage

            else -> Unit
        }
    }

    suspend fun accept(event: ProviderStreamEvent, collector: ProviderEventSink) {
        responded = true
        collector.emit(event)
        if (event is ProviderStreamEvent.Completed) completedUsage = event.usage
        reply.consume(event, projection)
    }

    fun usage(identity: ChatTurnUsageMetadata, result: ProviderUsage?): ChatTurnUsage? {
        val reports = listOfNotNull(result, completedUsage, latestUsage).filter(ProviderUsage::known)
        if (reports.isEmpty()) return null
        fun choose(field: (ProviderUsage) -> Long?) = reports.firstNotNullOfOrNull(field)
        return ChatTurnUsage(
            metadata = identity,
            promptTokens = choose(ProviderUsage::inputTokens),
            completionTokens = choose(ProviderUsage::outputTokens),
            totalTokens = choose(ProviderUsage::totalTokens),
            reasoningTokens = choose(ProviderUsage::reasoningTokens),
            cachedTokens = choose(ProviderUsage::cachedInputTokens),
            cacheWriteTokens = choose(ProviderUsage::cacheWriteInputTokens),
        )
    }
}

private fun ToolLoopOutcome.Failed.reject(): Nothing {
    if (reason == ToolLoopFailure.MODEL_INCOMPLETE || providerCode == ProviderFailureCode.STREAM_TRUNCATED) {
        throw RuntimeTaskInterruptedException()
    }
    providerCode?.let { throw ProviderException(ProviderFailure(it)) }
    throw DstuException(DstuError.unavailable("CHAT_TOOL_LOOP_${reason.name}", "chat tool loop could not continue"))
}
