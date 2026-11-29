package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.api.ChatUsageDailyReader
import com.deepstudent.features.chat.api.ChatUsageDailySummary
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * Read-only daily usage reader over the shared LLM_USAGE database. It rebuilds daily summaries
 * from the per-call `llm_usage_logs.date_key` exactly like the frozen desktop `getDailySummary`
 * (`host/platform/storage/llm-usage-repo.ts`, `repo.rs:564`): inclusive date bounds, days ordered
 * descending, every call with its tokens counted regardless of status, only explicit
 * `success`/`error` rows fill those counters, and cost stays null when unreported. The derived
 * `llm_usage_daily` table is never read or written and no triggers are added.
 */
class SqlChatUsageDailyReader(private val database: () -> SqlDatabase, private val logger: Logger = NoopLogger) : ChatUsageDailyReader {
    constructor(database: SqlDatabase, logger: Logger = NoopLogger) : this({ database }, logger)

    /** Frozen day query over `llm_usage_logs`; both [start] and [end] are inclusive. */
    override suspend fun read(start: LocalDate, end: LocalDate): List<ChatUsageDailySummary> = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        try {
            require(!start.isAfter(end)) { "usage day range must not be inverted" }
            val active = currentCoroutineContext()
            active.ensureActive()
            val arguments = listOf(SqlValue.Text(start.toString()), SqlValue.Text(end.toString()))
            val days = database().readSnapshot {
                query(DAILY_SUMMARY_SQL, arguments, ::dailySummaryRow)
            }
            active.ensureActive()
            trace("completed", days.size, started)
            days
        } catch (failure: CancellationException) {
            trace("cancelled", 0, started)
            throw failure
        } catch (failure: Exception) {
            trace("failed", 0, started)
            throw failure
        }
    }

    private fun dailySummaryRow(row: SqlRow): ChatUsageDailySummary = ChatUsageDailySummary(
        date = LocalDate.parse(row.text(0)),
        requestCount = row.long(1),
        successCount = row.long(2),
        errorCount = row.long(3),
        totalPromptTokens = row.long(4),
        totalCompletionTokens = row.long(5),
        totalTokens = row.long(6),
        totalEstimatedCostUsd = if (row.isNull(7)) null else row.double(7),
    )

    /** Fixed redacted fields only: day count, status and duration; never provider or content details. */
    private fun trace(status: String, days: Int, started: Long) {
        try {
            logger.log(
                LogRecord(
                    level = if (status == "failed") LogLevel.WARN else LogLevel.INFO,
                    event = "chat.usage_daily.read",
                    fields = JsonValue.Object.Builder()
                        .put("owner", "features/chat/data").put("database", "llm_usage")
                        .put("days", days).put("status", status)
                        .put("durationMillis", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
                        .build(),
                ),
            )
        } catch (_: Exception) { }
    }
}

/** Frozen desktop `getDailySummary` SELECT; the derived `llm_usage_daily` table is not referenced. */
private const val DAILY_SUMMARY_SQL = """SELECT date_key, COUNT(*) AS call_count,
        SUM(CASE WHEN status = 'success' THEN 1 ELSE 0 END) AS success_count,
        SUM(CASE WHEN status = 'error' THEN 1 ELSE 0 END) AS error_count,
        SUM(prompt_tokens) AS total_prompt_tokens,
        SUM(completion_tokens) AS total_completion_tokens,
        SUM(total_tokens) AS total_tokens,
        SUM(cost_estimate) AS total_cost_estimate
   FROM llm_usage_logs
  WHERE date_key >= ? AND date_key <= ?
  GROUP BY date_key
  ORDER BY date_key DESC
"""
