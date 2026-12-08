package com.deepstudent.app.runtime

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.automation.AutomationSessions
import com.deepstudent.app.runtime.tools.MainProviderToolRound
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatCompactionReceipt
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.api.ChatTurnEventSink
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.chat.backend.application.ChatGenerationTransport
import com.deepstudent.features.chat.backend.application.ChatVariantCall
import com.deepstudent.features.chat.backend.application.PreparedChatGeneration
import com.deepstudent.features.chat.backend.context.ContextTurn
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderException
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderRawConfig
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderUsage
import com.deepstudent.services.providers.api.ResolvedProviderConfig
import com.deepstudent.services.providers.backend.ProviderRawConfigDecoder
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import kotlinx.coroutines.CancellationException

internal fun interface MainGenerationAttachments {
    suspend fun prepare(plan: ChatGenerationPlan, target: ResolvedProviderConfig): StagedChatAttachments?
}

internal class MainChatGenerationTransport(
    private val config: ProviderConfigService,
    private val access: ProviderCallAccess,
    private val context: MainCompiledChatContext,
    private val modelPolicy: MainChatModelPolicy,
    private val attachments: MainGenerationAttachments,
    private val toolRounds: MainProviderToolRound? = null,
    private val allowUnauthenticatedTestLoopback: Boolean = false,
) : ChatGenerationTransport {
    private var goals: com.deepstudent.app.runtime.goal.MainGoalTurnSource? = null

    fun attachGoals(owner: com.deepstudent.app.runtime.goal.MainChatGoals) {
        check(goals == null) { "goal context already attached" }
        goals = com.deepstudent.app.runtime.goal.MainGoalTurnSource(owner)
    }

    override suspend fun prepare(plan: ChatGenerationPlan, slot: ChatGenerationSlot): ChatVariantCall = prepareSlot(plan, slot, null)

    override suspend fun prepareWithCompaction(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        acceptCommittedHistory: (ChatCompactionReceipt) -> Unit,
    ): ChatVariantCall {
        val canCompact = plan.request.intent is ChatGenerationIntent.Send && plan.history?.revision == plan.attempt.revision
        return prepareSlot(plan, slot, acceptCommittedHistory.takeIf { canCompact })
    }

    private suspend fun prepareSlot(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        acceptCommittedHistory: ((ChatCompactionReceipt) -> Unit)?,
    ): ChatVariantCall {
        val model = slot.model
        val decoded = ProviderRawConfigDecoder.decodeSelection(
            ProviderRawConfig(model.route.literal()),
            allowUnauthenticatedTestLoopback = allowUnauthenticatedTestLoopback,
        ).orThrow()
        if (decoded.profile.id != model.configId ||
            decoded.profile.model != model.modelId
        ) {
            reject(ProviderFailureCode.INVALID_CONFIGURATION)
        }
        val sandboxed = AutomationSessions.isAutomationSession(plan.request.sessionId)
        if (sandboxed && plan.request.attachments != null) reject(ProviderFailureCode.INVALID_CONFIGURATION)
        val approved = modelPolicy.requireModel(decoded, model.confirmation, plan.request.attachments)
        val target = config.resolve(approved.selection).orThrow()
        val durable = if (sandboxed) null else attachments.prepare(plan, target)
        val features = sandboxedFeatures(plan, slot, approved, sandboxed)
        val turn = MainProviderTurn(
            approved.selection,
            plan.request.sessionId,
            ProviderMessage(ProviderRole.USER, plan.prompt),
            tools = toolRounds?.advertisedTools(approved, features.scopedTools).orEmpty(),
            context = MainTurnContext(references = durable?.text.orEmpty(), features = features, allowMemory = !sandboxed),
        )
        val current = ContextTurn(plan.request.sessionId, plan.prompt, plan.user.id, plan.assistantId)
        val compiled = context.compileCaptured(
            turn,
            plan.attempt.taskId.value,
            current,
            approved,
            durable?.inlineMedia,
            plan.history,
            acceptCommittedHistory,
        )
        if (!compiled.fits) reject(ProviderFailureCode.CONTEXT_WINDOW_EXCEEDED)
        val usage = ChatTurnUsageMetadata(target.providerType, model.modelId, target.profile.id, target.adapterId)
        val collect = PreparedChatGeneration { scope, sink ->
            val messages = compiled.messages(durable?.sendMedia())
            if (toolRounds != null && turn.tools.isNotEmpty()) {
                toolRounds.collect(turn, approved, messages, compiled.estimatedInputTokens, usage, scope, sink)
            } else {
                stream(turn.selection, turn.sessionId, messages, usage, sink)
            }
        }
        return ChatVariantCall(usage, collect, compiled.estimatedInputTokens, durable?.records.orEmpty())
    }

    /**
     * Automation turns never read user features (project, skills, subagents, PTC) or append goal context; a user
     * session keeps the exact previous capture/append path.
     */
    private suspend fun sandboxedFeatures(
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        approved: MainChatModel,
        sandboxed: Boolean,
    ): MainChatTurnFeatures {
        if (sandboxed) return MainChatTurnFeatures.EMPTY
        val base = toolRounds?.captureFeatures(plan, slot, approved) ?: MainChatTurnFeatures.EMPTY
        return goals?.append(base, plan, slot) ?: base
    }

    private suspend fun stream(
        selection: ProviderSelection,
        session: String,
        messages: List<ProviderMessage>,
        usage: ChatTurnUsageMetadata,
        sink: ChatTurnEventSink,
    ): JsonValue.Object? {
        val history = MainProviderReplyHistory()
        val events = ProviderEventSink { event ->
            if (event is ProviderStreamEvent.UsageReported) {
                sink.emit(ChatTurnEvent.Usage(event.usage.forVariant(usage)))
            } else {
                event.toChatBlockEvent()?.let { sink.emit(it) }
            }
        }
        val result = config.call(
            selection,
            messages,
            sessionId = session,
            access = access,
            events = ProviderEventSink { history.consume(it, events) },
        ).orThrow()
        result.usage?.let { sink.emit(ChatTurnEvent.Usage(it.forVariant(usage))) }
        if (result.stopReason == ProviderStopReason.TOOL_CALL) reject(ProviderFailureCode.INVALID_CONFIGURATION)
        sink.emit(ChatTurnEvent.Completed)
        return history.metadata(result.nativeHistory)
    }
}

private fun <T> ProviderResult<T>.orThrow(): T = when (this) {
    is ProviderResult.Success -> value

    is ProviderResult.Failure -> {
        if (failure.code == ProviderFailureCode.STREAM_TRUNCATED) throw RuntimeTaskInterruptedException()
        throw ProviderException(failure)
    }

    ProviderResult.Cancelled -> throw CancellationException("configured provider call cancelled")
}

private fun reject(code: ProviderFailureCode): Nothing = throw ProviderException(ProviderFailure(code))

private fun ProviderUsage.forVariant(identity: ChatTurnUsageMetadata) = ChatTurnUsage(
    metadata = identity,
    promptTokens = inputTokens,
    completionTokens = outputTokens,
    totalTokens = totalTokens,
    reasoningTokens = reasoningTokens,
    cachedTokens = cachedInputTokens,
    cacheWriteTokens = cacheWriteInputTokens,
)
