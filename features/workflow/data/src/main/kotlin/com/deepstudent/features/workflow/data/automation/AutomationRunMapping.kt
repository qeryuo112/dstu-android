package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.AutomationAttempt
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationRunTimes
import com.deepstudent.features.workflow.api.AutomationTrigger
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import java.time.Instant

internal val RUN_COLUMNS =
    "id,automation_id,dedupe_key,trigger_type,scheduled_for,status,attempt,max_attempts,claimed_by,claimed_at," +
        "lease_expires_at,started_at,finished_at,next_attempt_at,session_id,delivered_json,summary,error,created_at,updated_at," +
        "retry_requested"

internal object AutomationRunMapping {
    fun decode(row: SqlRow): AutomationRun = AutomationRun(
        id = row.text(0),
        automationId = row.text(1),
        dedupeKey = row.text(2),
        trigger = trigger(row.text(3)),
        status = status(row.text(5)),
        attempt = AutomationAttempt(
            attempt = row.long(6).toInt(),
            maxAttempts = row.long(7).toInt(),
            owner = nullable(row, 8),
            claimedAt = nullable(row, 9)?.let(AutomationTimestamps::parse),
            leaseExpiresAt = nullable(row, 10)?.let(AutomationTimestamps::parse),
            retryRequested = row.long(20) != 0L,
        ),
        times = AutomationRunTimes(
            scheduledFor = AutomationTimestamps.parse(row.text(4)),
            createdAt = AutomationTimestamps.parse(row.text(18)),
            updatedAt = AutomationTimestamps.parse(row.text(19)),
            startedAt = nullable(row, 11)?.let(AutomationTimestamps::parse),
            finishedAt = nullable(row, 12)?.let(AutomationTimestamps::parse),
            nextAttemptAt = nullable(row, 13)?.let(AutomationTimestamps::parse),
        ),
        delivery = AutomationDelivery(
            sessionId = nullable(row, 14),
            markers = markers(nullable(row, 15)),
            summary = nullable(row, 16),
            error = nullable(row, 17),
        ),
    )

    private fun trigger(raw: String): AutomationTrigger = when (raw) {
        "manual" -> AutomationTrigger.MANUAL
        "retry" -> AutomationTrigger.RETRY
        "recovery" -> AutomationTrigger.RECOVERY
        else -> AutomationTrigger.SCHEDULE
    }

    private fun status(raw: String): AutomationRunStatus = STATUS_BY_TEXT[raw] ?: AutomationRunStatus.RUNNING

    private val STATUS_BY_TEXT = mapOf(
        "queued" to AutomationRunStatus.QUEUED,
        "running" to AutomationRunStatus.RUNNING,
        "retrying" to AutomationRunStatus.RETRYING,
        "success" to AutomationRunStatus.SUCCESS,
        "error" to AutomationRunStatus.ERROR,
        "timeout" to AutomationRunStatus.TIMEOUT,
        "heartbeat_ok" to AutomationRunStatus.HEARTBEAT_OK,
        "spawn_error" to AutomationRunStatus.SPAWN_ERROR,
        "cancelled" to AutomationRunStatus.CANCELLED,
        "skipped" to AutomationRunStatus.SKIPPED,
    )

    private fun markers(raw: String?): List<String> {
        if (raw == null) return emptyList()
        val parsed = runCatching { JsonValue.parse(raw) }.getOrNull()
        if (parsed !is JsonValue.Array) return emptyList()
        return parsed.values.mapNotNull { (it as? JsonValue.Text)?.value }
    }

    private fun nullable(row: SqlRow, index: Int): String? = if (row.isNull(index)) null else row.text(index)
}

internal val AutomationRunStatus.sqlText: String
    get() = when (this) {
        AutomationRunStatus.QUEUED -> "queued"
        AutomationRunStatus.RUNNING -> "running"
        AutomationRunStatus.RETRYING -> "retrying"
        AutomationRunStatus.SUCCESS -> "success"
        AutomationRunStatus.ERROR -> "error"
        AutomationRunStatus.TIMEOUT -> "timeout"
        AutomationRunStatus.HEARTBEAT_OK -> "heartbeat_ok"
        AutomationRunStatus.SPAWN_ERROR -> "spawn_error"
        AutomationRunStatus.CANCELLED -> "cancelled"
        AutomationRunStatus.SKIPPED -> "skipped"
    }

internal fun mergeMarkers(existing: List<String>, incoming: List<String>): List<String> = (existing + incoming).distinct()

internal fun List<String>.toJson(): String = JsonValue.array(map { JsonValue.text(it) }).literal()

internal fun parseMarkerJson(raw: String?): List<String> {
    if (raw == null) return emptyList()
    val parsed = runCatching { JsonValue.parse(raw) }.getOrNull()
    if (parsed !is JsonValue.Array) return emptyList()
    return parsed.values.mapNotNull { (it as? JsonValue.Text)?.value }
}

/**
 * One agent settlement. [expectedVersion] is the definition version this device admitted for the
 * attempt; [pendingMarker] is the terminal receipt the frozen contract owes after a normal success.
 */
data class AgentSettlement(
    val claim: AutomationClaim,
    val status: AutomationRunStatus,
    val delivery: AutomationDelivery,
    val now: Instant,
    val expectedVersion: Long,
    val pendingMarker: String?,
    val staleCode: String,
)

/** The conversation fact a settlement may write back, fenced to a named turn of the same version. */
data class AgentFence(val namedSessionId: String?)
