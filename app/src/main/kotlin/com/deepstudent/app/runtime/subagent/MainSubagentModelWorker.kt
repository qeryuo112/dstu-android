package com.deepstudent.app.runtime.subagent

import com.deepstudent.app.runtime.MainChatModel
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentRun
import com.deepstudent.features.chat.api.subagent.SubagentTask
import com.deepstudent.features.chat.api.subagent.SubagentWork
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.features.chat.backend.context.TokenEstimate
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderCancellation
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderException
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamResult
import com.deepstudent.services.providers.api.ProviderUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

internal data class MainSubagentModelUsage(
    val runId: String,
    val childTaskId: TaskId,
    val estimatedInputTokens: Long,
    val estimatedOutputTokens: Long,
    val reported: ProviderUsage?,
)

internal class MainSubagentModelWorker(
    private val model: MainChatModel,
    private val provider: ProviderConfigService,
    private val access: ProviderCallAccess,
    private val onUsage: (MainSubagentModelUsage) -> Unit,
) : SubagentWorker {
    private val counterMutex = Mutex()

    override suspend fun run(work: SubagentWork): String {
        require(work.kind == SubagentTask.MODEL && work.depth in 1..SubagentLimits.MAX_DEPTH) { "invalid model work" }
        require(work.quota.tokens > 0uL && work.quota.toolCalls == 0) { "invalid model work quota" }
        return withTimeout(minOf(work.quota.timeoutMillis, SubagentLimits.MAX_WORKER_MILLIS)) {
            val messages = listOf(ProviderMessage(ProviderRole.SYSTEM, SYSTEM), ProviderMessage(ProviderRole.USER, work.description))
            val input = estimateInput(messages)
            val selection = boundedSelection(input, work.quota.tokens)
            call(work.run, selection, messages, input).also { currentCoroutineContext().ensureActive() }
        }
    }

    private suspend fun estimateInput(messages: List<ProviderMessage>): Long = counterMutex.withLock {
        var tokens = REPLY_FRAMING_TOKENS
        for (message in messages) {
            val count = model.counter.tokens(message.text)
            require(count >= 0) { "invalid model token count" }
            tokens += FRAMING_TOKENS_PER_MESSAGE + count
        }
        tokens
    }

    private fun boundedSelection(input: Long, quota: ULong): ProviderSelection {
        val approved = model.selection
        val runtime = approved.runtime
        require(runtime.capabilities.text && runtime.capabilities.streaming) { "model does not support text streaming" }
        val window = requireNotNull(runtime.contextWindow) { "parent model context window is missing" }.toLong()
        val configured = minOf(runtime.parameters.maxOutputTokens, runtime.maxTokensLimit ?: Int.MAX_VALUE)
        require(input <= model.inputBudget && input < window && input.toULong() < quota && configured > 0) {
            "insufficient subagent token budget"
        }
        val output = minOf((window - input).toULong(), quota - input.toULong(), configured.toULong()).toInt()
        val bounded = approved.copy(
            runtime = runtime.copy(
                capabilities = runtime.capabilities.copy(tools = false, images = false, audio = false, video = false),
                parameters = runtime.parameters.copy(maxOutputTokens = output, extraBody = emptyMap(), typedExtraBody = emptyMap()),
            ),
        )
        val parentTarget = provider.resolve(approved).requireSuccess()
        val childTarget = provider.resolve(bounded).requireSuccess()
        if (parentTarget.route != childTarget.route || parentTarget.protocol != childTarget.protocol) {
            throw ProviderException(ProviderFailure(ProviderFailureCode.INVALID_CONFIGURATION))
        }
        return bounded
    }

    private suspend fun call(run: SubagentRun, selection: ProviderSelection, messages: List<ProviderMessage>, input: Long): String {
        val job = currentCoroutineContext().job
        job.ensureActive()
        val stream = ChildModelStream()
        try {
            val result = provider.call(
                selection,
                messages,
                tools = emptyList(),
                sessionId = run.agentSessionId,
                cancellation = ProviderCancellation { !job.isActive },
                access = access,
                events = { stream.accept(it) },
            ).requireSuccess()
            return stream.finish(result)
        } finally {
            if (stream.observed) onUsage(stream.usage(run, input))
        }
    }

    private companion object {
        const val SYSTEM = "Summarize only the supplied task. Return concise plain text. You have no tools or external resources."
        const val FRAMING_TOKENS_PER_MESSAGE = 4L
        const val REPLY_FRAMING_TOKENS = 3L
    }
}

private class ChildModelStream {
    private val text = StringBuilder()
    private var codePoints = 0
    private var terminal: ProviderStopReason? = null
    private var reported: ProviderUsage? = null
    var observed = false
        private set

    fun accept(event: ProviderStreamEvent) {
        observed = true
        if (terminal != null) throw invalidStream()
        when (event) {
            is ProviderStreamEvent.TextDelta -> append(event.text)

            is ProviderStreamEvent.ToolCallDelta -> throw invalidStream()

            is ProviderStreamEvent.UsageReported -> reported = event.usage

            is ProviderStreamEvent.Completed -> {
                remember(event.usage)
                terminal = event.stopReason
            }

            is ProviderStreamEvent.ReasoningDelta, is ProviderStreamEvent.ResponsesMetadata -> Unit
        }
    }

    fun finish(result: ProviderStreamResult): String {
        observed = true
        remember(result.usage)
        if (terminal != ProviderStopReason.STOP || result.stopReason != terminal || !result.text.contentEquals(text)) throw invalidStream()
        return text.toString()
    }

    fun usage(run: SubagentRun, input: Long) = MainSubagentModelUsage(
        run.runId,
        run.taskId,
        input,
        TokenEstimate.estimateTokens(text.toString()).toLong(),
        reported,
    )

    private fun remember(usage: ProviderUsage?) {
        if (usage?.known == true) reported = usage
    }

    private fun append(delta: String) {
        val limit = SubagentLimits.MAX_SUMMARY_CODE_POINTS
        if (delta.length > 2 * limit - text.length) throw invalidStream()
        val splitPair = text.isNotEmpty() && text.last().isHighSurrogate() && delta.first().isLowSurrogate()
        val count = delta.codePointCount(0, delta.length) - if (splitPair) 1 else 0
        if (count > limit - codePoints) throw invalidStream()
        text.append(delta)
        codePoints += count
    }
}

private fun invalidStream() = ProviderException(ProviderFailure(ProviderFailureCode.PROVIDER_ERROR))

private fun <T> ProviderResult<T>.requireSuccess(): T = when (this) {
    is ProviderResult.Success -> value
    is ProviderResult.Failure -> throw ProviderException(failure)
    ProviderResult.Cancelled -> throw CancellationException("subagent provider call cancelled")
}
