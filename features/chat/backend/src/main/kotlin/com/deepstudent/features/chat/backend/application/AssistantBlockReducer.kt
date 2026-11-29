package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import java.security.MessageDigest

/**
 * S3.10: ordered, generation-scoped reducer for one assistant message.
 *
 * Scope and ownership:
 * - one instance owns exactly one `messageId` + turn `generation`;
 * - local `sequence` numbers are assigned by the Android stream owner, are strictly increasing per
 *   accepted frame, and are independent from provider SSE ids or provider frame retransmissions;
 * - the reducer never executes tools, never writes storage, and never produces a tool result.
 *
 * Ordering rules:
 * - a lower-than-observed sequence is [AssistantAcceptance.Stale];
 * - an already observed sequence is [AssistantAcceptance.Duplicate] only when the canonical event
 *   fingerprint matches the last accepted frame, otherwise it is [AssistantAcceptance.Conflict]
 *   and neither frame changes block state;
 * - a higher sequence is applied immediately; gaps are counted, never waited for and never guessed.
 *
 * Content rules:
 * - `Text`/`Reasoning` deltas append verbatim to the adjacent same-kind segment, so legitimate
 *   repeated text ("ab" + "ab") is preserved exactly;
 * - switching between reasoning and content opens a new block, matching the frozen desktop
 *   interleaved segment behaviour (chat-pipeline/src/llm-adapter.ts);
 * - no content equality check ever merges, drops, or rewrites accepted text;
 * - text budgets are per-turn totals, not per block.
 *
 * Tool rules:
 * - tool call deltas are addressed by provider `index`; an id may arrive after the first fragment;
 * - `argumentsFragment` appends, `argumentsSnapshot` replaces the accumulated text exactly as the
 *   frozen Responses/Anthropic/Gemini adapters do;
 * - every payload is preflighted (per-call and per-turn argument bytes) before any identity, text
 *   or position mutation, so a rejection leaves the slot exactly as it was;
 * - a `complete = true` authoritative snapshot may revise a settled call while the turn streams
 *   (Gemini resends the same id/name with a corrected full snapshot). Identical content is a no-op,
 *   different content replaces and is re-validated;
 * - the argument text is exposed only in [AssistantToolState.ASSEMBLED], which requires a complete
 *   JSON object; a withheld or failed/cancelled call keeps no internal argument text at all;
 * - a plain fragment after an explicit `complete` is refused instead of rewriting a parsed call.
 */
class AssistantBlockReducer(
    private val messageId: String,
    private val generation: Long,
    private val limits: AssistantBlockLimits = AssistantBlockLimits(),
    private val logger: Logger = NoopLogger,
) {
    init {
        require(messageId.isNotBlank()) { "invalid assistant message id" }
        require(generation > 0) { "invalid assistant turn generation" }
    }

    private val blocks = ArrayList<MutableBlock>()
    private val tools = LinkedHashMap<Int, MutableTool>()

    /** Fingerprint of the last accepted frame only; a lower sequence is stale and never replayed. */
    private var lastFingerprint: ByteArray? = null
    private var contentChars = 0
    private var thinkingChars = 0
    private var toolBytes = 0
    private var phase = AssistantTurnPhase.STREAMING
    private var lastSequence = -1L
    private var skippedSequences = 0L

    /** Accepts one normalized frame; the cursor moves only on [AssistantAcceptance.Applied]. */
    fun accept(sequence: Long, event: AssistantStreamEvent): AssistantAcceptance {
        if (sequence < 0) return reject(sequence, AssistantRejection.INVALID_SEQUENCE)
        ordering(sequence, event)?.let { return it }
        val previous = lastSequence
        val outcome = apply(sequence, event)
        outcome.rejection?.let { return it }
        lastSequence = sequence
        // Gap growth is measured from the previously accepted cursor; the current frame is one step.
        skippedSequences += (sequence - previous - 1).coerceAtLeast(0)
        lastFingerprint = AssistantEventFingerprint.of(event)
        return AssistantAcceptance.Applied(sequence, outcome.changed)
    }

    fun snapshot(): AssistantTurnSnapshot = AssistantTurnSnapshot(
        messageId = messageId,
        generation = generation,
        phase = phase,
        lastSequence = lastSequence,
        skippedSequences = skippedSequences,
        blocks = blocks.map { it.project() },
    )

    // ------------------------------------------------------------------ ordering

    private fun ordering(sequence: Long, event: AssistantStreamEvent): AssistantAcceptance? {
        if (sequence < lastSequence) return AssistantAcceptance.Stale(sequence, lastSequence)
        if (sequence > lastSequence) return null
        val previous = lastFingerprint
        if (previous != null && MessageDigest.isEqual(previous, AssistantEventFingerprint.of(event))) {
            return AssistantAcceptance.Duplicate(sequence)
        }
        log("conflict", sequence, "different_frame_at_same_sequence")
        return AssistantAcceptance.Conflict(sequence, lastSequence)
    }

    // ------------------------------------------------------------------ dispatch

    private fun apply(sequence: Long, event: AssistantStreamEvent): Outcome = when (event) {
        is AssistantStreamEvent.Text -> applyText(sequence, event.delta, AssistantBlockKind.CONTENT)
        is AssistantStreamEvent.Reasoning -> applyText(sequence, event.delta, AssistantBlockKind.THINKING)
        is AssistantStreamEvent.ToolDelta -> applyTool(sequence, event)
        AssistantStreamEvent.Completed -> settleTerminal(sequence, AssistantTurnPhase.COMPLETED)
        AssistantStreamEvent.Cancelled -> settleTerminal(sequence, AssistantTurnPhase.CANCELLED)
        is AssistantStreamEvent.Failed -> settleTerminal(sequence, AssistantTurnPhase.FAILED)
    }

    private fun applyText(sequence: Long, delta: String, kind: AssistantBlockKind): Outcome {
        if (phase != AssistantTurnPhase.STREAMING) return frozen(sequence)
        if (delta.isEmpty()) return Outcome(null, changed = false)
        // Budgets are per-turn totals, so opening another block can never extend them.
        if (!fitsTextBudget(kind, delta.length)) return Outcome.rejection(reject(sequence, textBudget(kind)))
        val active = blocks.lastOrNull()
        if (active != null && active.kind == kind) {
            appendText(active, delta, sequence, kind)
            return Outcome(null, changed = true)
        }
        if (blocks.size >= limits.maxBlocks) return Outcome.rejection(reject(sequence, AssistantRejection.BLOCK_BUDGET))
        val block = MutableBlock(kind, blocks.size, sequence, assistantBlockId(messageId, generation, blocks.size))
        appendText(block, delta, sequence, kind)
        blocks += block
        log("block_opened", sequence, "kind=$kind,order=${block.order}")
        return Outcome(null, changed = true)
    }

    private fun fitsTextBudget(kind: AssistantBlockKind, length: Int): Boolean = when (kind) {
        AssistantBlockKind.THINKING -> thinkingChars + length <= limits.maxThinkingChars
        AssistantBlockKind.CONTENT -> contentChars + length <= limits.maxContentChars
        AssistantBlockKind.TOOL -> false
    }

    private fun textBudget(kind: AssistantBlockKind): AssistantRejection = if (kind == AssistantBlockKind.THINKING) {
        AssistantRejection.THINKING_BUDGET
    } else {
        AssistantRejection.TEXT_BUDGET
    }

    private fun appendText(block: MutableBlock, delta: String, sequence: Long, kind: AssistantBlockKind) {
        block.append(delta, sequence)
        if (kind == AssistantBlockKind.THINKING) thinkingChars += delta.length else contentChars += delta.length
    }

    private fun settleTerminal(sequence: Long, terminal: AssistantTurnPhase): Outcome {
        if (phase != AssistantTurnPhase.STREAMING) return frozen(sequence)
        phase = terminal
        if (terminal == AssistantTurnPhase.COMPLETED) {
            tools.values.forEach { tool -> tool.finalize(sequence) }
        } else {
            tools.values.forEach { tool -> withhold(tool) }
        }
        log("terminal", sequence, "phase=$terminal,tools=${tools.size}")
        return Outcome(null, changed = true)
    }

    private fun frozen(sequence: Long): Outcome {
        log("terminal_noop", sequence, "phase=$phase")
        return Outcome(null, changed = false)
    }

    // ------------------------------------------------------------------ tools

    private fun applyTool(sequence: Long, event: AssistantStreamEvent.ToolDelta): Outcome {
        if (event.index < 0) return Outcome.rejection(reject(sequence, AssistantRejection.INVALID_TOOL_INDEX))
        if (!event.hasPayload()) return Outcome.rejection(reject(sequence, AssistantRejection.INVALID_TOOL_DELTA))
        val tool = tools[event.index]
        return if (tool == null) openTool(sequence, event) else updateTool(sequence, tool, event)
    }

    private fun openTool(sequence: Long, event: AssistantStreamEvent.ToolDelta): Outcome {
        if (phase != AssistantTurnPhase.STREAMING) return frozen(sequence)
        if (tools.size >= limits.maxTools) {
            return Outcome.rejection(reject(sequence, AssistantRejection.TOOL_BUDGET))
        }
        // A tool row is a block too, so it cannot bypass the shared block budget.
        if (blocks.size >= limits.maxBlocks) {
            return Outcome.rejection(reject(sequence, AssistantRejection.BLOCK_BUDGET))
        }
        val tool = MutableTool(index = event.index)
        val proposal = tool.propose(event, limits.maxToolArgumentBytes)
            ?: return Outcome.rejection(reject(sequence, AssistantRejection.TOOL_ARGUMENT_BUDGET))
        if (proposal.bytes > limits.maxToolArgumentBytesTotal - toolBytes) {
            return Outcome.rejection(reject(sequence, AssistantRejection.TOOL_ARGUMENT_BUDGET))
        }
        commitProposal(sequence, tool, proposal, event)
        tools[event.index] = tool
        blocks += MutableBlock(
            AssistantBlockKind.TOOL,
            blocks.size,
            sequence,
            assistantBlockId(messageId, generation, blocks.size),
            tool = tool,
        )
        log("tool_opened", sequence, "index=${event.index},tools=${tools.size}")
        return Outcome(null, changed = true)
    }

    private fun updateTool(sequence: Long, tool: MutableTool, event: AssistantStreamEvent.ToolDelta): Outcome {
        if (phase != AssistantTurnPhase.STREAMING) return frozen(sequence)
        if (!tool.identityCompatible(event)) {
            log("tool_identity_conflict", sequence, "index=${event.index}")
            return Outcome.rejection(reject(sequence, AssistantRejection.TOOL_IDENTITY_CONFLICT))
        }
        if (tool.state != AssistantToolState.PENDING) return reviseSettledTool(sequence, tool, event)
        return appendPending(sequence, tool, event)
    }

    private fun appendPending(sequence: Long, tool: MutableTool, event: AssistantStreamEvent.ToolDelta): Outcome {
        val proposal = preflight(sequence, tool, event)
        if (proposal is ProposalResult.Rejected) return Outcome.rejection(proposal.acceptance)
        if (proposal !is ProposalResult.Ready) return Outcome.rejection(reject(sequence, AssistantRejection.TOOL_ARGUMENT_BUDGET))
        commitProposal(sequence, tool, proposal.value, event)
        if (proposal.value.complete) log("tool_state", sequence, "state=${tool.state}")
        return Outcome(null, changed = true)
    }

    /**
     * Commits a preflighted payload and re-derives the turn total from the text the slot really
     * keeps: a completion that withholds a call drops its text, so its budget is released too.
     */
    private fun commitProposal(sequence: Long, tool: MutableTool, proposal: MutableTool.Proposal, event: AssistantStreamEvent.ToolDelta) {
        val before = tool.argumentsBytes
        tool.commit(sequence, proposal, event)
        toolBytes += tool.argumentsBytes - before
    }

    /**
     * Only an authoritative `complete = true` snapshot may revise an assembled call. Identity was
     * already checked by [updateTool], so a repeated identical id/name is allowed. A withheld call
     * stays withheld for the rest of the stream: its argument text was dropped and never resurrects.
     */
    private fun reviseSettledTool(sequence: Long, tool: MutableTool, event: AssistantStreamEvent.ToolDelta): Outcome {
        val revisable = tool.state == AssistantToolState.ASSEMBLED &&
            tool.acceptsAuthoritativeRevision(event)
        if (!revisable) {
            log("tool_settled_reject", sequence, "state=${tool.state},index=${event.index}")
            val reason = if (tool.state == AssistantToolState.WITHHELD) {
                AssistantRejection.TOOL_WITHHELD
            } else {
                AssistantRejection.TOOL_ALREADY_ASSEMBLED
            }
            return Outcome.rejection(reject(sequence, reason))
        }
        val proposal = preflight(sequence, tool, event)
        if (proposal is ProposalResult.Rejected) return Outcome.rejection(proposal.acceptance)
        if (proposal !is ProposalResult.Ready) return Outcome.rejection(reject(sequence, AssistantRejection.TOOL_ARGUMENT_BUDGET))
        if (proposal.value.arguments == tool.arguments) {
            log("tool_revised_noop", sequence, "index=${event.index}")
            return Outcome(null, changed = false)
        }
        commitProposal(sequence, tool, proposal.value, event)
        log("tool_revised", sequence, "state=${tool.state},index=${event.index}")
        return Outcome(null, changed = true)
    }

    /** Preflights one payload against per-call and per-turn budgets without mutating the slot. */
    private fun preflight(sequence: Long, tool: MutableTool, event: AssistantStreamEvent.ToolDelta): ProposalResult {
        val proposal = tool.propose(event, limits.maxToolArgumentBytes)
            ?: return ProposalResult.Rejected(reject(sequence, AssistantRejection.TOOL_ARGUMENT_BUDGET))
        val total = toolBytes - tool.argumentsBytes + proposal.bytes
        if (total > limits.maxToolArgumentBytesTotal) {
            return ProposalResult.Rejected(reject(sequence, AssistantRejection.TOOL_ARGUMENT_BUDGET))
        }
        return ProposalResult.Ready(proposal)
    }

    /** Drops the call's internal argument text; nothing is exposed afterwards. */
    private fun withhold(tool: MutableTool) {
        toolBytes -= tool.argumentsBytes
        tool.withhold()
    }

    // ------------------------------------------------------------------ helpers

    private fun reject(sequence: Long, reason: AssistantRejection): AssistantAcceptance {
        log("rejected", sequence, "reason=$reason")
        return AssistantAcceptance.Rejected(reason)
    }

    /** Diagnostics only: stage, generation, sequence and non-content counters. */
    private fun log(stage: String, sequence: Long, detail: String) {
        runCatching {
            logger.info(
                "chat.assistant_block.$stage",
                JsonValue.obj(
                    "owner" to JsonValue.text("features/chat/backend"),
                    "stage" to JsonValue.text(stage),
                    "generation" to JsonValue.integer(generation),
                    "sequence" to JsonValue.integer(sequence),
                    "detail" to JsonValue.text(detail),
                ),
            )
        }
    }

    private class Outcome(val rejection: AssistantAcceptance?, val changed: Boolean) {
        companion object {
            fun rejection(acceptance: AssistantAcceptance): Outcome = Outcome(acceptance, changed = false)
        }
    }

    private sealed interface ProposalResult {
        class Ready(val value: MutableTool.Proposal) : ProposalResult
        class Rejected(val acceptance: AssistantAcceptance) : ProposalResult
    }

    private class MutableBlock(
        val kind: AssistantBlockKind,
        val order: Int,
        val firstSequence: Long,
        val blockId: String,
        val tool: MutableTool? = null,
    ) {
        var text: String = ""
            private set
        private var textPosition: Long = firstSequence

        fun append(delta: String, sequence: Long) {
            text += delta
            textPosition = sequence
        }

        fun project(): AssistantBlockSnapshot = AssistantBlockSnapshot(
            blockId = blockId,
            kind = kind,
            order = order,
            firstSequence = firstSequence,
            position = tool?.position ?: textPosition,
            text = text,
            tool = tool?.view(),
        )
    }
}

/**
 * Tool slot state machine. [propose] only plans a payload; nothing on the slot changes until the
 * reducer has accepted the per-call and per-turn budgets and calls [commit].
 */
internal class MutableTool(
    val index: Int,
    var toolCallId: String? = null,
    var toolName: String? = null,
    var arguments: String = "",
    var state: AssistantToolState = AssistantToolState.PENDING,
    var position: Long = 0,
) {
    val argumentsBytes: Int get() = utf8Length(arguments)

    /** Plans the next argument text; null means the candidate exceeds [maxBytes] UTF-8 bytes. */
    fun propose(event: AssistantStreamEvent.ToolDelta, maxBytes: Int): Proposal? {
        var candidate = event.argumentsSnapshot ?: arguments
        val fragment = event.argumentsFragment
        if (fragment != null && fragment.isNotEmpty()) candidate += fragment
        if (utf8Length(candidate) > maxBytes) return null
        return Proposal(candidate, event.complete, event)
    }

    /** Applies an accepted proposal: identity, argument text, position and completion in one step. */
    fun commit(sequence: Long, proposal: Proposal, event: AssistantStreamEvent.ToolDelta) {
        adoptIdentity(event)
        arguments = proposal.arguments
        position = sequence
        if (proposal.complete) settle()
    }

    /** Turn completion: a pending call is validated exactly like an explicit completion. */
    fun finalize(sequence: Long) {
        position = maxOf(position, sequence)
        settle()
    }

    fun withhold() {
        state = AssistantToolState.WITHHELD
        arguments = ""
    }

    fun view(): AssistantToolView = AssistantToolView(
        state = state,
        index = index,
        toolCallId = toolCallId,
        toolName = toolName,
        arguments = if (state == AssistantToolState.ASSEMBLED) arguments else null,
    )

    fun identityCompatible(event: AssistantStreamEvent.ToolDelta): Boolean =
        matches(toolCallId, event.toolCallId) && matches(toolName, event.name)

    /** A full snapshot that carries only the identity this slot already owns. */
    fun acceptsAuthoritativeRevision(event: AssistantStreamEvent.ToolDelta): Boolean =
        event.complete && event.argumentsSnapshot != null && event.argumentsFragment.isNullOrEmpty() &&
            identityCompatible(event)

    private fun settle() {
        state = when {
            toolName.isNullOrBlank() -> AssistantToolState.WITHHELD
            isAssembledToolArguments(arguments) -> AssistantToolState.ASSEMBLED
            else -> AssistantToolState.WITHHELD
        }
        if (state == AssistantToolState.WITHHELD) arguments = ""
    }

    private fun adoptIdentity(event: AssistantStreamEvent.ToolDelta) {
        if (event.toolCallId != null && toolCallId == null) toolCallId = event.toolCallId
        if (event.name != null && toolName == null) toolName = event.name
    }

    private fun matches(current: String?, incoming: String?): Boolean = incoming == null || current == null || current == incoming

    class Proposal(val arguments: String, val complete: Boolean, val event: AssistantStreamEvent.ToolDelta) {
        val bytes: Int get() = utf8Length(arguments)
    }

    private companion object {
        fun utf8Length(value: String): Int = value.toByteArray(Charsets.UTF_8).size
    }
}

private fun AssistantStreamEvent.ToolDelta.hasPayload(): Boolean =
    toolCallId != null || name != null || !argumentsFragment.isNullOrEmpty() ||
        argumentsSnapshot != null || complete
