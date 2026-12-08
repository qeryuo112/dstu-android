package com.deepstudent.features.workflow.data.automation

import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Owns the terminal notification receipt: which finished runs still owe a notification, the stable
 * time of the next attempt, and the narrow marker/retry instructions the delivery loop applies.
 * Only terminal runs are visible here, so a retrying run can never look like a finished receipt.
 */
internal class SqlAutomationNotificationStore(private val database: () -> SqlDatabase) {
    suspend fun pendingNotificationRuns(now: Instant, limit: Int = 8, automationId: String? = null): List<AutomationRun> =
        withContext(Dispatchers.IO) {
            val bounded = limit.coerceIn(1, 200)
            database().readSnapshot { pendingNotificationRuns(now, bounded, automationId) }
        }

    /**
     * Stable time of the earliest receipt this automation still owes: `next_attempt_at`, else the
     * finish time, else the last update. It never depends on the `now` of a particular query, so a
     * retry already scheduled in the future is still reported.
     */
    suspend fun nextPendingNotificationAt(automationId: String): Instant? = withContext(Dispatchers.IO) {
        database().readSnapshot { nextPendingNotificationAt(automationId) }
    }

    suspend fun markDelivery(run: AutomationRun, channel: String, present: Boolean, alsoClear: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val active = currentCoroutineContext()
            database().transaction {
                active.ensureActive()
                applyDelivery(run, channel, present, alsoClear).also { active.ensureActive() }
            }
        }

    /** Frozen `setNotificationRetryAt`: fenced by attempt/status and by the receipt still being pending. */
    suspend fun setPendingRetryAt(run: AutomationRun, retryAt: Instant?, now: Instant): Boolean = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        database().transaction {
            active.ensureActive()
            applyPendingRetryAt(run, retryAt, now).also { active.ensureActive() }
        }
    }

    private fun SqlReadOperations.pendingNotificationRuns(now: Instant, limit: Int, automationId: String?): List<AutomationRun> {
        val filter = if (automationId == null) "" else " AND automation_id=?"
        val args = buildList {
            add(SqlValue.Text(AutomationTimestamps.format(now)))
            if (automationId != null) add(SqlValue.Text(automationId))
            add(SqlValue.Integer(limit.toLong()))
        }
        return query(
            "SELECT $RUN_COLUMNS FROM automation_runs WHERE $TERMINAL_AND_DUE AND $PENDING_RECEIPT$filter " +
                "ORDER BY updated_at ASC,id ASC LIMIT ?",
            args,
        ) { AutomationRunMapping.decode(it) }
    }

    private fun SqlReadOperations.nextPendingNotificationAt(automationId: String): Instant? = query(
        "SELECT next_attempt_at,finished_at,updated_at FROM automation_runs " +
            "WHERE automation_id=? AND $TERMINAL_STATUS AND $PENDING_RECEIPT",
        listOf(SqlValue.Text(automationId)),
    ) { row -> coalescedReceiptTime(row) }
        .filterNotNull()
        .mapNotNull { raw -> runCatching { AutomationTimestamps.parse(raw) }.getOrNull() }
        .minOrNull()

    /** `next_attempt_at ?: finished_at ?: updated_at` of one receipt row. */
    private fun coalescedReceiptTime(row: com.deepstudent.platform.database.SqlRow): String? {
        for (index in 0..2) {
            if (row.isNull(index)) continue
            val raw = row.text(index)
            if (raw.isNotBlank()) return raw
        }
        return null
    }

    private fun SqlOperations.applyDelivery(run: AutomationRun, channel: String, present: Boolean, alsoClear: String?): Boolean {
        val current = fencedMarkers(run) ?: return false
        val updated = markerUpdate(current, channel, present, alsoClear)
        // A delivered receipt clears the pending marker and its retry time even when the backup
        // already carried the same channel; every other marker stays untouched.
        val clearsRetryAt = present && alsoClear == PENDING_MARKER
        if (!clearsRetryAt && updated == current) return true
        val assignment = if (clearsRetryAt) "delivered_json=?,next_attempt_at=NULL" else "delivered_json=?"
        execute(
            "UPDATE automation_runs SET $assignment WHERE id=? AND attempt=? AND status=?",
            listOf(
                SqlValue.Text(updated.toJson()),
                SqlValue.Text(run.id),
                SqlValue.Integer(run.attempt.attempt.toLong()),
                SqlValue.Text(run.status.sqlText),
            ),
        )
        return true
    }

    /** Current markers of the run, only while its attempt and terminal status still match the receipt. */
    private fun SqlOperations.fencedMarkers(run: AutomationRun): List<String>? {
        val row = query(
            "SELECT attempt,status,delivered_json FROM automation_runs WHERE id=?",
            listOf(SqlValue.Text(run.id)),
        ) {
            Triple(it.long(0), it.text(1), if (it.isNull(2)) null else it.text(2))
        }.singleOrNull() ?: return null
        if (row.first != run.attempt.attempt.toLong() || row.second != run.status.sqlText) return null
        return parseMarkerJson(row.third)
    }

    private fun markerUpdate(current: List<String>, channel: String, present: Boolean, alsoClear: String?): List<String> {
        val alreadyPresent = channel in current
        val changed = when {
            present && !alreadyPresent -> current + channel
            !present && alreadyPresent -> current - channel
            else -> current
        }
        return if (alsoClear == null) changed else changed - alsoClear
    }

    private fun SqlOperations.applyPendingRetryAt(run: AutomationRun, retryAt: Instant?, now: Instant): Boolean {
        val fence = listOf(
            SqlValue.Text(run.id),
            SqlValue.Integer(run.attempt.attempt.toLong()),
            SqlValue.Text(run.status.sqlText),
        )
        val stillPending = query(
            "SELECT COUNT(*) FROM automation_runs WHERE id=? AND attempt=? AND status=? AND $PENDING_RECEIPT",
            fence,
        ) { it.long(0) }.single()
        if (stillPending == 0L) return false
        execute(
            "UPDATE automation_runs SET next_attempt_at=?,updated_at=? WHERE id=? AND attempt=? AND status=? AND $PENDING_RECEIPT",
            listOf(
                retryAt?.let { SqlValue.Text(AutomationTimestamps.format(it)) } ?: SqlValue.Null,
                SqlValue.Text(AutomationTimestamps.format(now)),
            ) + fence,
        )
        return true
    }

    private companion object {
        const val PENDING_MARKER = "notification_pending"
        const val TERMINAL_STATUS = "status IN ('success','error','timeout','spawn_error')"
        const val TERMINAL_AND_DUE =
            "$TERMINAL_STATUS AND (next_attempt_at IS NULL OR julianday(next_attempt_at)<=julianday(?))"

        /** Frozen `json_each` predicate; invalid or non-array JSON maps to an empty array instead of failing. */
        const val PENDING_RECEIPT =
            "EXISTS (SELECT 1 FROM json_each(CASE WHEN json_valid(automation_runs.delivered_json) " +
                "AND json_type(automation_runs.delivered_json)='array' THEN automation_runs.delivered_json ELSE '[]' END) " +
                "WHERE json_each.value='$PENDING_MARKER')"
    }
}
