package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.api.ChatUsageAccounting
import com.deepstudent.features.chat.api.ChatUsageSource

/** Heuristic counts used only for the prompt or completion counts the provider did not report. */
internal data class ChatUsageEstimate(val promptTokens: Long, val completionTokens: Long) {
    init {
        require(promptTokens >= 0 && completionTokens >= 0) { "invalid usage estimate" }
    }
}

/** Normalized usage row plus the provenance label persisted with it. */
internal data class AccountedChatUsage(val usage: ChatTurnUsage, val source: ChatUsageSource)

/**
 * Normalizes one reported turn usage without inventing measurements. Both authoritative counters,
 * or one derived exactly from a consistent report total, count as api; only missing split counts
 * are estimated (heuristic when neither counted dimension is usable, mixed when one is measured
 * plus one estimated). Explicit zeros stay measurements, optional cache/reasoning values pass
 * through unchanged and never enter totals, and a report total inconsistent with both present
 * counters is recomputed as their checked sum. Overflow and mismatched usage metadata fail with
 * fixed redacted errors.
 */
internal class ChatUsageNormalizer(private val logger: Logger = NoopLogger) {
    fun resolve(
        metadata: ChatTurnUsageMetadata,
        reported: ChatTurnUsage?,
        estimate: () -> ChatUsageEstimate,
        taskId: TaskId? = null,
    ): AccountedChatUsage {
        val started = System.nanoTime()
        if (reported != null) {
            check(reported.metadata == metadata) { "chat usage normalization rejected: usage metadata mismatch" }
        }
        val (prompt, completion, source) = resolveCounts(reported, estimate)
        val usage = ChatTurnUsage(
            metadata = metadata,
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = checkedSum(prompt, completion),
            reasoningTokens = reported?.reasoningTokens,
            cachedTokens = reported?.cachedTokens,
            cacheWriteTokens = reported?.cacheWriteTokens,
            accounting = ChatUsageAccounting(source),
        )
        log(source, taskId, started)
        return AccountedChatUsage(usage, source)
    }

    private fun resolveCounts(reported: ChatTurnUsage?, estimate: () -> ChatUsageEstimate): Counts {
        val measuredPrompt = reported?.promptTokens
        val measuredCompletion = reported?.completionTokens
        val prompt = measuredPrompt ?: complement(reported?.totalTokens, measuredCompletion)
        val completion = measuredCompletion ?: complement(reported?.totalTokens, measuredPrompt)
        if (prompt != null && completion != null) return Counts(prompt, completion, ChatUsageSource.API)

        val guess = estimate()
        val source = if (prompt == null && completion == null) ChatUsageSource.HEURISTIC else ChatUsageSource.MIXED
        return Counts(prompt ?: guess.promptTokens, completion ?: guess.completionTokens, source)
    }

    private data class Counts(val prompt: Long, val completion: Long, val source: ChatUsageSource)

    /** Reads the other split from a report total only when it stays consistent with the known count. */
    private fun complement(total: Long?, known: Long?): Long? = if (total == null || known == null || total < known) null else total - known

    private fun checkedSum(left: Long, right: Long): Long {
        if (left > Long.MAX_VALUE - right) error("chat usage normalization rejected: usage total overflow")
        return left + right
    }

    private fun log(source: ChatUsageSource, taskId: TaskId?, started: Long) {
        try {
            val fields = JsonValue.Object.Builder()
                .put("owner", "features/chat/backend")
                .put("stage", "normalize")
                .put("status", "accounted")
                .put("outcome", source.wireValue)
                .put("source", source.wireValue)
                .put("durationMillis", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
            taskId?.let { fields.put("taskId", it.value) }
            logger.log(LogRecord(LogLevel.INFO, "chat.usage.normalize", taskId = taskId, fields = fields.build()))
        } catch (_: Exception) { }
    }
}
