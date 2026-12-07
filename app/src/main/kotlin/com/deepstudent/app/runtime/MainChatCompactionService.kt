package com.deepstudent.app.runtime

import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.api.ChatCompactionCommit
import com.deepstudent.features.chat.api.ChatCompactionRange
import com.deepstudent.features.chat.api.ChatCompactionReceipt
import com.deepstudent.features.chat.api.ChatCompactionSummary
import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatContextHistoryReader
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.MemoryFlushSegment
import com.deepstudent.features.chat.data.SqlChatCompactionStore
import com.deepstudent.features.notes.api.MemoryNotes
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Owns compaction preparation, atomic chat persistence and post-commit memory recovery. */
internal class MainChatCompactionService(
    private val history: ChatContextHistoryReader,
    database: () -> SqlDatabase,
    providers: ProviderConfigService,
    access: ProviderCallAccess,
    private val memory: MemoryNotes,
    private val backgroundScope: CoroutineScope,
    private val logger: Logger = AndroidOperationLogger,
) {
    private val store = SqlChatCompactionStore(database)
    private val summarizer = MainCompactionSummarizer(providers, access)
    private val flushWorker = MainMemoryFlushWorker(store, memory, providers, access, logger)
    private val flushMutex = Mutex()

    suspend fun compact(
        sessionId: String,
        selection: ProviderSelection,
        automatic: Boolean,
        countTokens: suspend (String) -> Int,
    ): Boolean {
        val captured = history.capture(sessionId) ?: return false
        return compactCaptured(captured, selection, automatic, countTokens) != null
    }

    suspend fun compactCaptured(
        captured: ChatContextHistory,
        selection: ProviderSelection,
        automatic: Boolean,
        countTokens: suspend (String) -> Int,
    ): ChatCompactionReceipt? {
        val expectedRevision = captured.revision ?: return null
        val started = System.nanoTime()
        val correlation = correlationId()
        val request = try {
            prepareCommit(captured, selection, automatic, countTokens)
        } catch (cancelled: CancellationException) {
            log(correlation, "prepare", "cancelled", started)
            throw cancelled
        } catch (failure: Exception) {
            log(correlation, "prepare", "failed", started)
            throw failure
        }
        if (request == null) {
            log(correlation, "prepare", "not_committed", started)
            return null
        }
        val receipt = persist(request, expectedRevision, correlation, started) ?: return null
        if (request.memoryFlushSegments.isNotEmpty()) scheduleFlush(request.sessionId, selection)
        return receipt
    }

    private suspend fun prepareCommit(
        captured: ChatContextHistory,
        selection: ProviderSelection,
        automatic: Boolean,
        countTokens: suspend (String) -> Int,
    ): ChatCompactionCommit? {
        val conversation = captured.turn.conversation
        val usable = usableTokens(selection)
        val range = MainCompactionPlanner.plan(captured, usable, automatic, countTokens) ?: return null
        val segments = freezeSegments(captured, range)
        val summary = summarizer.summarize(range, selection, automatic, usable, countTokens) ?: return null
        currentCoroutineContext().ensureActive()
        return ChatCompactionCommit(
            sessionId = conversation.session.id,
            range = ChatCompactionRange(
                captured.compaction?.id,
                conversation.messages.map(ChatMessage::id),
                range.start,
                range.endExclusive,
            ),
            summary = ChatCompactionSummary(
                text = summary.text,
                reason = if (automatic) "auto" else "manual",
                automatic = automatic,
                degraded = summary.degraded,
                modelId = selection.profile.model,
                modelConfigId = selection.profile.id,
            ),
            createdAtMillis = maxOf(System.currentTimeMillis(), conversation.messages.last().timestamp),
            memoryFlushSegments = segments,
        )
    }

    private suspend fun freezeSegments(captured: ChatContextHistory, range: MainCompactionRange): List<MemoryFlushSegment> {
        if (!captured.memoryEnabled || memory.isMemoryPrivacyMode() || !memory.isMemoryAutoExtractEnabled()) return emptyList()
        return MainCompactionFlushSegments.freeze(captured.turn.conversation.session.id, captured.compaction?.id, range)
    }

    private suspend fun persist(
        request: ChatCompactionCommit,
        expectedRevision: String,
        correlation: CorrelationId,
        started: Long,
    ): ChatCompactionReceipt? = try {
        store.commitAndCapture(request, expectedRevision).also { receipt ->
            val outcome = when {
                receipt == null -> "stale_history"
                request.summary.degraded -> "committed_static"
                else -> "committed"
            }
            log(correlation, "persist", outcome, started)
        }
    } catch (cancelled: CancellationException) {
        log(correlation, "persist", "cancelled", started)
        throw cancelled
    } catch (failure: Exception) {
        log(correlation, "persist", "commit_failed", started)
        throw failure
    }

    /** Recovery uses the next enabled turn's approved provider, never the chat writer transaction. */
    fun recoverPending(selection: ProviderSelection) = scheduleFlush(null, selection)

    private fun scheduleFlush(sessionId: String?, selection: ProviderSelection) {
        backgroundScope.launch(Dispatchers.IO) {
            flushMutex.withLock {
                val started = System.nanoTime()
                try {
                    flushWorker.drain(sessionId, selection)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    log(correlationId(), "background_drain", "pending", started, LogLevel.WARN, "memory.flush.recovery_pending")
                }
            }
        }
    }

    private fun usableTokens(selection: ProviderSelection): Int {
        val window = selection.runtime.contextWindow ?: 32_768
        val output = selection.runtime.parameters.maxOutputTokens.coerceAtMost(window / 2)
        return (window - output).coerceAtLeast(0)
    }

    private fun correlationId() = CorrelationId.parse(UUID.randomUUID().toString())

    private fun log(
        correlation: CorrelationId,
        stage: String,
        outcome: String,
        startedNanos: Long,
        level: LogLevel = LogLevel.INFO,
        event: String = "chat.compaction",
    ) {
        val owner = if (stage == "background_drain") "chat/memory-flush" else "chat/compaction"
        val fields = JsonValue.Object.Builder().put("owner", owner).put("stage", stage).put("outcome", outcome)
            .put("duration_ms", (System.nanoTime() - startedNanos).coerceAtLeast(0L) / 1_000_000L).build()
        runCatching { logger.log(LogRecord(level, event, correlationId = correlation, fields = fields)) }
    }
}
