package com.deepstudent.app.runtime

import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatMessage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Plans the frozen, exclusive middle range and retains a suffix starting at a complete user turn. */
internal object MainCompactionPlanner {
    suspend fun plan(
        captured: ChatContextHistory,
        usableTokens: Int,
        automatic: Boolean,
        countTokens: suspend (String) -> Int,
    ): MainCompactionRange? {
        val transcript = CompactionTranscript(captured)
        val visible = transcript.visibleHistory() ?: return null
        val turns = completedTurns(visible)
        if (turns.size < 2) return null
        val costs = turns.map { turn ->
            currentCoroutineContext().ensureActive()
            countTokens(transcript.render(visible.subList(turn.first, turn.last + 1))).coerceAtLeast(1)
        }
        val tailBudget = if (automatic) {
            (usableTokens * TAIL_RATIO).toInt().coerceIn(MIN_TAIL_TOKENS, MAX_TAIL_TOKENS)
        } else {
            (costs.sumOf(Int::toLong) * TAIL_RATIO).toLong().coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        val firstTailTurn = tailIndex(costs, tailBudget)
        if (firstTailTurn == 0) return null
        val start = turns.first().first
        val end = turns[firstTailTurn].first
        return MainCompactionRange(
            visible[start].id,
            visible[end].id,
            transcript.render(visible.subList(start, end)),
            transcript.previousSummary,
        )
    }

    private fun completedTurns(messages: List<ChatMessage>): List<IntRange> = buildList {
        var start = -1
        var hasAssistant = false
        for ((index, message) in messages.withIndex()) {
            if (message.role == "user") {
                if (hasAssistant) add(start until index)
                start = index
                hasAssistant = false
            } else if (start >= 0 && message.role == "assistant") {
                hasAssistant = true
            }
        }
        if (hasAssistant) add(start until messages.size)
    }

    private fun tailIndex(costs: List<Int>, budget: Int): Int {
        var index = costs.lastIndex
        var used = costs[index].toLong()
        while (index > 0 && used + costs[index - 1] <= budget) {
            used += costs[--index]
        }
        return index
    }

    private const val TAIL_RATIO = 0.25
    private const val MIN_TAIL_TOKENS = 2_000
    private const val MAX_TAIL_TOKENS = 64_000
}

internal class MainCompactionRange(val start: String, val endExclusive: String, val text: String, val previousSummary: String?)

private class CompactionTranscript(private val captured: ChatContextHistory) {
    private val conversation = captured.turn.conversation
    private val blocksByMessage = conversation.blocks.groupBy(ChatBlock::messageId)
    private val summaries = conversation.blocks.filter { it.type == SUMMARY_BLOCK }.mapTo(hashSetOf(), ChatBlock::messageId)
    val previousSummary: String? get() = captured.compaction?.let { active ->
        blocksByMessage[active.summaryMessageId]?.firstOrNull { it.type == SUMMARY_BLOCK && it.storage.deletedAt == null }
            ?.details?.content?.takeIf(String::isNotBlank)
    }

    fun visibleHistory(): List<ChatMessage>? {
        val raw = conversation.messages.filter { it.storage.deletedAt == null && it.id !in summaries }
        val active = captured.compaction ?: return raw
        if (previousSummary == null) return null
        val summaryOnly = active.tailStartMessageId == active.summaryMessageId
        val boundary = if (summaryOnly) active.rangeEndMessageId else active.tailStartMessageId
        val start = raw.indexOfFirst { it.id == boundary }
        if (start < 0) return null
        return raw.drop(start + if (summaryOnly) 1 else 0)
    }

    fun render(messages: List<ChatMessage>): String = messages.joinToString("\n\n") { message ->
        val role = if (message.role == "user") "USER" else "ASSISTANT"
        val variant = message.variantItems()?.firstOrNull { it.id == message.links.activeVariantId }
        val ids = (variant?.blockIds ?: message.blockIds).toHashSet()
        val body = blocksByMessage[message.id].orEmpty().asSequence()
            .filter { it.id in ids && it.storage.deletedAt == null && it.type != SUMMARY_BLOCK }
            .sortedBy(ChatBlock::blockIndex)
            .mapNotNull { it.storage.llmContent ?: it.details.content ?: it.details.toolOutput?.literal() }
            .filter(String::isNotBlank)
            .joinToString("\n")
        "[#${message.id} $role]\n$body"
    }

    private companion object {
        const val SUMMARY_BLOCK = "compaction_summary"
    }
}
