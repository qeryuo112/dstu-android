package com.deepstudent.features.chat.backend.application.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.application.AssistantAcceptance
import com.deepstudent.features.chat.backend.application.AssistantBlockKind
import com.deepstudent.features.chat.backend.application.AssistantBlockReducer
import com.deepstudent.features.chat.backend.application.AssistantBlockSnapshot
import com.deepstudent.features.chat.backend.application.AssistantRejection
import com.deepstudent.features.chat.backend.application.AssistantStreamEvent
import com.deepstudent.features.chat.backend.application.AssistantToolState
import com.deepstudent.features.chat.backend.application.AssistantToolView
import com.deepstudent.features.chat.backend.application.AssistantTurnPhase
import com.deepstudent.features.chat.backend.application.AssistantTurnSnapshot
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamResult

/** One model-declared tool call. [arguments] is null when the declaration was withheld or truncated. */
data class ModelToolDeclaration(val callId: String, val name: String, val arguments: JsonValue.Object?) {
    override fun toString(): String = "ModelToolDeclaration(callId=$callId, name=$name, " +
        "arguments=${if (arguments == null) "withheld" else "present"})"
}

/** Frozen reading of one assistant stream: verbatim text, reasoning and non-executable declarations. */
data class ToolModelRoundOutput(
    val result: ProviderStreamResult,
    val text: String,
    val reasoning: String?,
    val calls: List<ModelToolDeclaration>,
) {
    override fun toString(): String = "ToolModelRoundOutput(stopReason=${result.stopReason}, " +
        "textLength=${text.length}, reasoningLength=${reasoning?.length ?: 0}, calls=${calls.size})"
}

/** Stable collector failure codes; never carry raw argument text or model content. */
enum class ToolModelRoundFailure { INVALID_TOOL_STREAM, DUPLICATE_CALL_ID, TOOL_IDENTITY_CONFLICT }

class ToolModelRoundException(val code: ToolModelRoundFailure) : Exception(code.name)

/**
 * Consumes one successful provider stream through the S3.10 assistant reducer and freezes it.
 *
 * The collector assigns local sequences, validates tool call identity against the known provider
 * contract (`[A-Za-z0-9_-]{1,128}` names, non-empty ids up to 128 UTF-8 bytes without control
 * characters) and never grants execution: a declaration is exposed only after a `TOOL_CALL`
 * completion, and only with argument text the reducer assembled into a complete JSON object.
 * Budget rejections (tool count, block count, per-call or per-turn argument bytes) and any other
 * reducer rejection that is not an already-settled slot fail the whole round with
 * [ToolModelRoundFailure.INVALID_TOOL_STREAM] instead of publishing a silently truncated batch.
 * The first fatal code is sticky: every later [accept] and [finish] replays it, so a caller that
 * catches one rejection cannot resume the same inspector with a completion.
 * Declarations withheld or rejected after assembly surface as `arguments = null`.
 */
class ToolModelRoundCollector(messageId: String, generation: Long) {
    private val reducer = AssistantBlockReducer(messageId, generation)
    private var sequence = 0L
    private var terminal = false
    private var completedStopReason: ProviderStopReason? = null
    private var finished = false
    private val rejectedToolIndices = HashSet<Int>()
    private var failure: ToolModelRoundFailure? = null

    fun accept(event: ProviderStreamEvent) {
        rethrowFailure()
        if (terminal || finished) fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        val mapped = mapEvent(event) ?: return
        applyAcceptance(reducer.accept(sequence++, mapped), mapped)
    }

    private fun mapEvent(event: ProviderStreamEvent): AssistantStreamEvent? = when (event) {
        is ProviderStreamEvent.TextDelta -> AssistantStreamEvent.Text(event.text)

        is ProviderStreamEvent.ReasoningDelta -> AssistantStreamEvent.Reasoning(event.text)

        is ProviderStreamEvent.ToolCallDelta -> toolEvent(event)

        is ProviderStreamEvent.UsageReported, is ProviderStreamEvent.ResponsesMetadata -> null

        is ProviderStreamEvent.Completed -> {
            completedStopReason = event.stopReason
            terminal = true
            AssistantStreamEvent.Completed
        }
    }

    private fun applyAcceptance(acceptance: AssistantAcceptance, mapped: AssistantStreamEvent) {
        when (acceptance) {
            is AssistantAcceptance.Applied -> Unit

            is AssistantAcceptance.Rejected -> recordRejection(acceptance.reason, mapped)

            is AssistantAcceptance.Duplicate,
            is AssistantAcceptance.Stale,
            is AssistantAcceptance.Conflict,
            -> fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        }
    }

    private fun recordRejection(reason: AssistantRejection, mapped: AssistantStreamEvent) {
        when (reason) {
            AssistantRejection.TOOL_ALREADY_ASSEMBLED, AssistantRejection.TOOL_WITHHELD ->
                if (mapped is AssistantStreamEvent.ToolDelta) {
                    rejectedToolIndices += mapped.index
                } else {
                    fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
                }

            AssistantRejection.TOOL_IDENTITY_CONFLICT -> fail(ToolModelRoundFailure.TOOL_IDENTITY_CONFLICT)

            else -> fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        }
    }

    fun finish(result: ProviderStreamResult): ToolModelRoundOutput {
        rethrowFailure()
        if (finished || !terminal) fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        if (completedStopReason != result.stopReason) fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        val snapshot = reducer.snapshot()
        if (snapshot.phase != AssistantTurnPhase.COMPLETED) fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        finished = true
        val calls = if (result.stopReason == ProviderStopReason.TOOL_CALL) declarations(snapshot) else emptyList()
        return ToolModelRoundOutput(
            result = result,
            text = textOf(snapshot, AssistantBlockKind.CONTENT),
            reasoning = textOf(snapshot, AssistantBlockKind.THINKING).ifEmpty { null },
            calls = calls,
        )
    }

    private fun toolEvent(event: ProviderStreamEvent.ToolCallDelta): AssistantStreamEvent.ToolDelta {
        event.id?.let(::validateCallId)
        event.name?.let(::validateName)
        return AssistantStreamEvent.ToolDelta(
            index = event.index,
            toolCallId = event.id,
            name = event.name,
            argumentsFragment = event.argumentsFragment.takeUnless { event.argumentsComplete },
            argumentsSnapshot = event.argumentsFragment.takeIf { event.argumentsComplete },
            complete = event.argumentsComplete,
        )
    }

    private fun declarations(snapshot: AssistantTurnSnapshot): List<ModelToolDeclaration> {
        val seen = HashSet<String>()
        val calls = ArrayList<ModelToolDeclaration>()
        for (block in snapshot.blocks) {
            if (block.kind == AssistantBlockKind.TOOL) calls += declaration(block, seen)
        }
        return calls
    }

    private fun declaration(block: AssistantBlockSnapshot, seen: MutableSet<String>): ModelToolDeclaration {
        val tool = block.tool ?: fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        val callId = tool.toolCallId ?: fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        val name = tool.toolName ?: fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        validateCallId(callId)
        validateName(name)
        if (!seen.add(callId)) fail(ToolModelRoundFailure.DUPLICATE_CALL_ID)
        return ModelToolDeclaration(callId, name, exposedArguments(tool))
    }

    private fun exposedArguments(tool: AssistantToolView): JsonValue.Object? =
        if (tool.state != AssistantToolState.ASSEMBLED || tool.index in rejectedToolIndices) {
            null
        } else {
            tool.arguments?.let { JsonValue.parseObject(it, "tool arguments") }
        }

    private fun textOf(snapshot: AssistantTurnSnapshot, kind: AssistantBlockKind): String =
        snapshot.blocks.filter { it.kind == kind }.joinToString(separator = "") { it.text }

    private fun validateCallId(callId: String) {
        if (callId.isEmpty() ||
            callId.any { it.isISOControl() } ||
            callId.toByteArray(Charsets.UTF_8).size > MAX_CALL_ID_BYTES
        ) {
            fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
        }
    }

    private fun validateName(name: String) {
        if (!TOOL_NAME.matches(name)) fail(ToolModelRoundFailure.INVALID_TOOL_STREAM)
    }

    private fun fail(code: ToolModelRoundFailure): Nothing {
        if (failure == null) failure = code
        throw ToolModelRoundException(checkNotNull(failure))
    }

    /** A fatal rejection keeps the collector unusable: every later call replays the first code. */
    private fun rethrowFailure() {
        failure?.let { throw ToolModelRoundException(it) }
    }

    private companion object {
        const val MAX_CALL_ID_BYTES = 128
        val TOOL_NAME = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
