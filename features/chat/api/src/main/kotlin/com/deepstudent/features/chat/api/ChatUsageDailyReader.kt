package com.deepstudent.features.chat.api

import java.time.LocalDate

/**
 * One aggregated usage day rebuilt from the shared `llm_usage_logs` ledger, mirroring the frozen
 * desktop `DailySummary` query columns. Success and error count only rows with that explicit
 * status; every row contributes its tokens and call regardless of status.
 */
data class ChatUsageDailySummary(
    val date: LocalDate,
    val requestCount: Long,
    val successCount: Long,
    val errorCount: Long,
    val totalPromptTokens: Long,
    val totalCompletionTokens: Long,
    val totalTokens: Long,
    /** Null when no row of the day reported a cost; an explicitly reported 0.0 stays 0.0. */
    val totalEstimatedCostUsd: Double?,
)

/** Read-only daily usage query. Both bounds are inclusive UTC days; days come ordered descending. */
interface ChatUsageDailyReader {
    suspend fun read(start: LocalDate, end: LocalDate): List<ChatUsageDailySummary>
}
