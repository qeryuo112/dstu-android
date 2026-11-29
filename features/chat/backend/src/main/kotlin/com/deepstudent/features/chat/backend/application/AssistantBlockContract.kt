package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.json.JsonValue
import java.security.MessageDigest
import java.util.UUID

/**
 * S3.10: pure assistant block contract for one turn generation.
 *
 * The types in this file carry normalized provider events and reducer outputs only. They never
 * execute tools, never reference the chat repository, and never describe permission or approval.
 * `toString` is redacted for every value that can hold model text or tool arguments.
 */

enum class AssistantBlockKind { CONTENT, THINKING, TOOL }

/**
 * Tool declaration state. [ASSEMBLED] means the argument text parsed as a JSON object, nothing
 * more: it is not an execution grant, not an approval, and not a tool result.
 */
enum class AssistantToolState { PENDING, ASSEMBLED, WITHHELD }

enum class AssistantTurnPhase { STREAMING, COMPLETED, CANCELLED, FAILED }

enum class AssistantRejection {
    STALE_GENERATION,
    INVALID_SEQUENCE,
    TEXT_BUDGET,
    THINKING_BUDGET,
    BLOCK_BUDGET,
    TOOL_BUDGET,
    TOOL_ARGUMENT_BUDGET,
    INVALID_TOOL_INDEX,
    INVALID_TOOL_DELTA,
    INVALID_TEXT_DELTA,
    TOOL_IDENTITY_CONFLICT,
    TOOL_ALREADY_ASSEMBLED,
    TOOL_WITHHELD,
}

/**
 * One normalized stream event. `Text`/`Reasoning` deltas are appended verbatim, including
 * legitimate repeated text. [ToolDelta.argumentsSnapshot] is a complete replacement (Responses,
 * Anthropic, Gemini final snapshots), while [ToolDelta.argumentsFragment] is appended as-is.
 */
sealed interface AssistantStreamEvent {
    data class Text(val delta: String) : AssistantStreamEvent {
        override fun toString(): String = "AssistantStreamEvent.Text(length=${delta.length})"
    }

    data class Reasoning(val delta: String) : AssistantStreamEvent {
        override fun toString(): String = "AssistantStreamEvent.Reasoning(length=${delta.length})"
    }

    data class ToolDelta(
        val index: Int,
        val toolCallId: String? = null,
        val name: String? = null,
        val argumentsFragment: String? = null,
        val argumentsSnapshot: String? = null,
        val complete: Boolean = false,
    ) : AssistantStreamEvent {
        override fun toString(): String = "AssistantStreamEvent.ToolDelta(index=$index,complete=$complete," +
            "id=${toolCallId != null},name=${name != null}," +
            "fragmentLength=${argumentsFragment?.length ?: 0}," +
            "snapshotLength=${argumentsSnapshot?.length ?: 0})"
    }

    data object Completed : AssistantStreamEvent

    data object Cancelled : AssistantStreamEvent

    data class Failed(val reason: String) : AssistantStreamEvent {
        override fun toString(): String = "AssistantStreamEvent.Failed(length=${reason.length})"
    }
}

sealed interface AssistantAcceptance {
    /** [position] is the local sequence that last changed this turn; [changed] is false for no-ops. */
    data class Applied(val position: Long, val changed: Boolean) : AssistantAcceptance

    data class Duplicate(val sequence: Long) : AssistantAcceptance

    data class Stale(val sequence: Long, val lastSequence: Long) : AssistantAcceptance

    /** A repeated sequence number carrying a different frame: neither frame touches block state. */
    data class Conflict(val sequence: Long, val lastSequence: Long) : AssistantAcceptance

    data class Rejected(val reason: AssistantRejection) : AssistantAcceptance
}

/**
 * Per-turn budgets. `maxContentChars`/`maxThinkingChars` apply to the sum of every content or
 * thinking block in the turn, so opening another segment cannot extend them; `maxBlocks` covers
 * text and tool rows together.
 */
data class AssistantBlockLimits(
    val maxContentChars: Int = 262_144,
    val maxThinkingChars: Int = 262_144,
    val maxBlocks: Int = 512,
    val maxTools: Int = 128,
    val maxToolArgumentBytes: Int = 65_536,
    val maxToolArgumentBytesTotal: Int = 262_144,
) {
    init {
        require(maxContentChars > 0 && maxThinkingChars > 0) { "invalid text budget" }
        require(maxBlocks in 1..4096) { "invalid block budget" }
        require(maxTools in 1..1024) { "invalid tool budget" }
        require(maxToolArgumentBytes in 1..4 * 1024 * 1024) { "invalid tool argument budget" }
        require(maxToolArgumentBytesTotal in maxToolArgumentBytes..16 * 1024 * 1024) {
            "invalid total tool argument budget"
        }
    }
}

/** Tool-specific projection; [arguments] is present only in the [AssistantToolState.ASSEMBLED] state. */
data class AssistantToolView(
    val state: AssistantToolState,
    val index: Int,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val arguments: String? = null,
) {
    override fun toString(): String = "AssistantToolView(state=$state,index=$index,name=${toolName != null}," +
        "argumentsLength=${arguments?.length ?: 0})"
}

/**
 * Read-only block projection for replay comparison.
 *
 * [order] is the zero-based first-appearance order inside the message, [firstSequence] is the
 * local sequence that opened the block and [position] the local sequence that last changed it.
 * [text] is the verbatim content/thinking text and empty for tool blocks.
 */
data class AssistantBlockSnapshot(
    val blockId: String,
    val kind: AssistantBlockKind,
    val order: Int,
    val firstSequence: Long,
    val position: Long,
    val text: String,
    val tool: AssistantToolView? = null,
) {
    init {
        require(order >= 0) { "invalid block order" }
        require(kind == AssistantBlockKind.TOOL || tool == null) { "tool view on text block" }
        require(kind != AssistantBlockKind.TOOL || tool != null) { "missing tool view" }
    }

    override fun toString(): String = "AssistantBlockSnapshot(kind=$kind,order=$order,textLength=${text.length}," +
        "tool=${tool?.state ?: "none"})"
}

/** One turn generation. [skippedSequences] counts gaps accepted without waiting for missing frames. */
data class AssistantTurnSnapshot(
    val messageId: String,
    val generation: Long,
    val phase: AssistantTurnPhase,
    val lastSequence: Long,
    val skippedSequences: Long,
    val blocks: List<AssistantBlockSnapshot>,
) {
    override fun toString(): String = "AssistantTurnSnapshot(generation=$generation,phase=$phase,lastSequence=$lastSequence," +
        "skippedSequences=$skippedSequences,blocks=${blocks.size})"
}

/**
 * `blk_` plus a UUID derived only from the message identity, turn generation and the block's
 * first-appearance order. Including the generation keeps two generations of the same message from
 * sharing ids, and replaying one event sequence reproduces the same ids.
 */
internal fun assistantBlockId(messageId: String, generation: Long, order: Int): String = "blk_" + UUID.nameUUIDFromBytes(
    "$messageId:$generation:$order:assistant-block".encodeToByteArray(),
)

/**
 * Canonical fingerprint used only to tell a retransmitted frame at the same local sequence from a
 * conflicting frame. It never deduplicates stream content: two different frames always differ.
 */
internal object AssistantEventFingerprint {
    fun of(event: AssistantStreamEvent): ByteArray = digest(
        when (event) {
            is AssistantStreamEvent.Text -> "text|" + field(event.delta)

            is AssistantStreamEvent.Reasoning -> "reasoning|" + field(event.delta)

            is AssistantStreamEvent.ToolDelta ->
                "tool|" + event.index + "|" +
                    field(event.toolCallId) + field(event.name) + field(event.argumentsFragment) +
                    field(event.argumentsSnapshot) + event.complete

            AssistantStreamEvent.Completed -> "completed"

            AssistantStreamEvent.Cancelled -> "cancelled"

            is AssistantStreamEvent.Failed -> "failed|" + field(event.reason)
        },
    )

    /** Length-prefixed field so a literal "null" cannot collide with an absent field. */
    private fun field(value: String?): String = if (value == null) "N;" else "S${value.length}:$value;"

    private fun digest(canonical: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
}

/** Shared validity check: only a JSON object can ever be exposed as assembled tool arguments. */
internal fun isAssembledToolArguments(arguments: String): Boolean =
    runCatching { JsonValue.parseObject(arguments, "tool arguments") }.isSuccess
