package com.deepstudent.features.chat.backend.context

import com.deepstudent.core.common.json.JsonValue

/**
 * chat_v2/pipeline/helpers.rs — microcompact layer: replace old tool outputs
 * with deterministic placeholders without touching persisted messages. Frozen
 * desktop host/plugins/chat-pipeline/src/microcompact.ts semantics:
 * pairs stay intact, only content/data_json change, pinned messages never
 * enter the placeholder boundary and the most recent K user turns keep full
 * output. Tool payloads are plain JsonValue values (string placeholder), no
 * hand-rolled escaping. Statistics come from the replacement result.
 */
object Microcompact {

    const val KEEP_RECENT_USER_TURNS = 3

    /** Tool outputs below this token count are not worth a placeholder. */
    const val MIN_TOKENS = 256

    /** transient_messages.rs metadata kinds. */
    const val TRANSIENT_SKILL_METADATA_KIND = "skill_instruction"
    const val TRANSIENT_REQUEST_ANCHOR_METADATA_KIND = "request_context_anchor"
    const val COMPACTION_SUMMARY_METADATA_KIND = "compaction_summary"

    fun isTransientSkillMessage(message: LegacyChatMessage): Boolean =
        message.metadata?.kind == TRANSIENT_SKILL_METADATA_KIND && message.metadata?.hidden == true

    fun isTransientLlmOnlyMessage(message: LegacyChatMessage): Boolean {
        if (isTransientSkillMessage(message)) return true
        return message.metadata?.kind == TRANSIENT_REQUEST_ANCHOR_METADATA_KIND &&
            message.metadata?.hidden == true
    }

    /** Pinned messages never enter the placeholder boundary. */
    fun isPinnedHistoryMessage(message: LegacyChatMessage): Boolean = isTransientLlmOnlyMessage(message) ||
        message.metadata?.kind == COMPACTION_SUMMARY_METADATA_KIND

    /** Batch value under the current history: `U - K`. */
    fun batchEligibleTurns(history: List<LegacyChatMessage>): Int {
        val userTurns = history.count { it.role == "user" && !isPinnedHistoryMessage(it) }
        return maxOf(0, userTurns - KEEP_RECENT_USER_TURNS)
    }

    /**
     * Anchor advance decision. Without a compaction event (lineage unchanged)
     * the anchor is frozen, only defensively clamped to the current batch value.
     */
    fun advanceAnchor(previous: Anchor?, activeCompactionId: String?, batchEligibleUserTurns: Int): Pair<Anchor, Int> {
        if (previous != null && previous.lineage == activeCompactionId) {
            val effective = minOf(previous.eligibleUserTurns, batchEligibleUserTurns)
            return previous to effective
        }
        return Anchor(activeCompactionId, batchEligibleUserTurns) to batchEligibleUserTurns
    }

    /**
     * Replaces tool outputs of the oldest [eligibleUserTurns] user turns with a
     * deterministic placeholder. Returns (rows, replacements) where each
     * replacement records its own source row (never a text-shape guess). The
     * input list is never mutated.
     */
    fun microcompactOldToolOutputs(
        history: List<LegacyChatMessage>,
        eligibleUserTurns: Int,
        estimate: (String) -> Int = TokenEstimate::estimateTokens,
    ): MicrocompactResult {
        if (eligibleUserTurns == 0) return MicrocompactResult(history.toList(), emptyList())
        val boundary = placeholderBoundary(history, eligibleUserTurns)
            ?: return MicrocompactResult(history.toList(), emptyList())
        return applyPlaceholders(history, boundary, estimate)
    }

    /** Head slice covered by this batch: (protectFrom, toolNames). */
    private fun placeholderBoundary(history: List<LegacyChatMessage>, eligibleUserTurns: Int): Boundary? {
        val userIndices = history.withIndex()
            .filter { it.value.role == "user" && !isPinnedHistoryMessage(it.value) }
            .map { it.index }
        val maxEligible = maxOf(0, userIndices.size - KEEP_RECENT_USER_TURNS)
        val eligible = minOf(eligibleUserTurns, maxEligible)
        if (eligible == 0) return null
        return Boundary(protectFrom = userIndices[eligible], toolNames = toolNames(history))
    }

    private fun toolNames(history: List<LegacyChatMessage>): Map<String, String> =
        history.mapNotNull { it.toolCall }.associate { it.id to it.toolName }

    private fun applyPlaceholders(history: List<LegacyChatMessage>, boundary: Boundary, estimate: (String) -> Int): MicrocompactResult {
        val out = ArrayList<LegacyChatMessage>(history.size)
        val replacements = mutableListOf<Replacement>()
        history.forEachIndexed { index, message ->
            val tokens = replacementTokens(message, index, boundary, estimate)
            if (tokens == null) {
                out.add(message)
            } else {
                val placeholder = placeholderText(message, boundary, tokens)
                replacements.add(Replacement(index, tokens, placeholder))
                out.add(replaceRow(message, placeholder))
            }
        }
        return MicrocompactResult(out, replacements)
    }

    /** Tokens of a replaceable old tool output; null keeps the row untouched. */
    private fun replacementTokens(message: LegacyChatMessage, index: Int, boundary: Boundary, estimate: (String) -> Int): Int? {
        if (index >= boundary.protectFrom) return null
        if (isPinnedHistoryMessage(message)) return null
        val result = message.toolResult ?: return null
        val tokens = estimate(message.content)
        if (tokens < MIN_TOKENS) return null
        return tokens
    }

    private fun placeholderText(message: LegacyChatMessage, boundary: Boundary, tokens: Int): String {
        val callId = message.toolResult?.callId.orEmpty()
        val toolName = boundary.toolNames[callId] ?: "unknown"
        return "[旧工具输出已省略：$toolName，原约 $tokens tokens；原文保留在会话记录中]"
    }

    private fun replaceRow(message: LegacyChatMessage, placeholder: String): LegacyChatMessage = message.copy(
        content = placeholder,
        toolResult = message.toolResult?.copy(dataJson = JsonValue.text(placeholder)),
    )

    /** Tool call/result pairing check (validate_tool_chain). */
    fun validateToolChain(history: List<LegacyChatMessage>): Boolean {
        val pending = HashSet<String>()
        for (message in history) {
            message.toolCall?.let { pending.add(it.id) }
            message.toolResult?.let { pending.remove(it.callId) }
        }
        return pending.isEmpty()
    }

    /**
     * Broken-chain repair: drop orphan tool results, synthesize placeholder
     * results for dangling calls (history-replay.ts repairToolChain).
     */
    fun repairToolChain(history: List<LegacyChatMessage>): Pair<List<LegacyChatMessage>, Int> {
        val calls = history.mapNotNull { it.toolCall?.id }.toSet()
        val results = history.mapNotNull { it.toolResult?.callId }.toSet()
        val kept = history.filter { it.toolResult == null || it.toolResult.callId in calls }
        val dropped = history.size - kept.size
        val dangling = calls.filterNot { it in results }
        var synthesized = 0
        val out = kept.toMutableList()
        for (id in dangling) {
            val index = out.indexOfFirst { it.toolCall?.id == id }
            if (index < 0) continue
            out.add(insertAt(out, index), placeholderResult(id))
            synthesized++
        }
        return out to (dropped + synthesized)
    }

    /** First position after the call row not occupied by a later result row. */
    private fun insertAt(rows: List<LegacyChatMessage>, callIndex: Int): Int {
        var at = callIndex + 1
        while (at < rows.size && rows[at].toolResult != null) at++
        return at
    }

    private fun placeholderResult(callId: String): LegacyChatMessage {
        val placeholder =
            "Error: tool result unavailable (execution was interrupted before a result was recorded)"
        return makeEmptyMessage("tool", placeholder).copy(
            toolResult = LegacyToolResult(callId = callId, ok = false, error = placeholder),
        )
    }

    data class Boundary(val protectFrom: Int, val toolNames: Map<String, String>)

    /** One replaced output with its original token count. */
    data class Replacement(val messageIndex: Int, val originalTokens: Int, val placeholder: String) {
        override fun toString(): String = "Replacement(messageIndex=$messageIndex, originalTokens=$originalTokens)"
    }

    data class MicrocompactResult(val rows: List<LegacyChatMessage>, val replacements: List<Replacement>)

    data class Anchor(
        /** Active compaction record id; a change means a compaction event. */
        val lineage: String?,
        /** Head user turns allowed to be placeholder-ized. */
        val eligibleUserTurns: Int,
    )
}
