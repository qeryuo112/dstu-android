package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Owns every terminal run transition: plain finish, the agent settlement, cancellation and the
 * shared attempt/owner/status fence. Claiming and reading stay in [SqlAutomationRunStore]; the
 * terminal notification receipt is read back by [SqlAutomationNotificationStore].
 */
internal class SqlAutomationRunCompletion(private val database: () -> SqlDatabase, private val logger: Logger = NoopLogger) {
    suspend fun finish(claim: AutomationClaim, status: AutomationRunStatus, delivery: AutomationDelivery, now: Instant): Boolean =
        withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            val active = currentCoroutineContext()
            val db = database()
            try {
                val changed = db.transaction {
                    active.ensureActive()
                    val updated = completeRun(claim, status, delivery, now)
                    active.ensureActive()
                    updated
                }
                AutomationOpLog.info(logger, "finish", claim.run.automationId, if (changed) status.name.lowercase() else "stale", started)
                changed
            } catch (failure: Throwable) {
                AutomationOpLog.failure(logger, "finish", claim.run.automationId, started, failure)
                throw failure
            }
        }

    suspend fun cancel(runId: String, now: Instant): Boolean = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val active = currentCoroutineContext()
        val db = database()
        try {
            val changed = db.transaction {
                active.ensureActive()
                val result = cancelRun(runId, now)
                active.ensureActive()
                result
            }
            AutomationOpLog.info(logger, "cancel", runId, if (changed) "cancelled" else "stale", started)
            changed
        } catch (failure: Throwable) {
            AutomationOpLog.failure(logger, "cancel", runId, started, failure)
            throw failure
        }
    }

    internal fun SqlOperations.completeRun(
        claim: AutomationClaim,
        status: AutomationRunStatus,
        delivery: AutomationDelivery,
        now: Instant,
    ): Boolean {
        val runId = claim.run.id
        val row = query(
            "SELECT attempt,status,automation_id,claimed_by FROM automation_runs WHERE id=?",
            listOf(SqlValue.Text(runId)),
        ) { RowFence(it.long(0), it.text(1), it.text(2), if (it.isNull(3)) null else it.text(3)) }.singleOrNull() ?: return false
        if (!matchesAttempt(row.attempt, claim.run.attempt.attempt)) return false
        if (!fenceOwner(claim)) return false
        if (row.status != "running" || row.owner != claim.run.attempt.owner) return false
        execute(COMPLETE_RUN_SQL, completionArgs(runId, claim.run.attempt.attempt, status, delivery, now))
        finalizeOnce(row.automationId, now)
        pruneHistory(row.automationId)
        return true
    }

    /**
     * Settles a finished agent turn in the same transaction as the run. The run fence is the original
     * attempt/owner and [AgentSettlement.expectedVersion]; a definition edited since admission closes
     * only this old run as a stale admission error, while a live version records the reply, owes the
     * terminal receipt and writes the named session id without bumping the version. With [allowRetry]
     * a retryable failure first uses the retry store's own attempt/backoff decision, and only an
     * exhausted attempt writes the terminal pending receipt.
     */
    internal fun SqlOperations.settleAgent(
        settlement: AgentSettlement,
        fence: AgentFence,
        allowRetry: Boolean,
        retries: SqlAutomationRetryStore,
    ): Boolean {
        val row = agentFence(settlement.claim) ?: return false
        val live = liveDefinitionVersion(row.automationId)
        if (live == null || live != settlement.expectedVersion) return closeStaleAgentRun(settlement, row)
        if (allowRetry && settlement.status in RETRYABLE_FAILURES) {
            when (retries.retryDecision(this, settlement.claim, settlement.delivery, settlement.now)) {
                RetryDecision.FENCED -> return false
                RetryDecision.SCHEDULED -> return true
                RetryDecision.EXHAUSTED -> Unit
            }
        }
        return settleLiveAgentRun(settlement, fence, row)
    }

    suspend fun finishAgent(
        settlement: AgentSettlement,
        fence: AgentFence,
        allowRetry: Boolean,
        retries: SqlAutomationRetryStore,
    ): Boolean = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        database().transaction {
            active.ensureActive()
            settleAgent(settlement, fence, allowRetry, retries).also { active.ensureActive() }
        }
    }

    /** The claimed row, only while this exact attempt/owner still owns it; otherwise `null`. */
    private fun SqlOperations.agentFence(claim: AutomationClaim): RowFence? {
        if (!fenceOwner(claim)) return null
        val row = query(
            "SELECT attempt,status,automation_id,claimed_by FROM automation_runs WHERE id=?",
            listOf(SqlValue.Text(claim.run.id)),
        ) { RowFence(it.long(0), it.text(1), it.text(2), if (it.isNull(3)) null else it.text(3)) }.singleOrNull()
            ?: return null
        if (!matchesAttempt(row.attempt, claim.run.attempt.attempt)) return null
        if (row.status != "running" || row.owner != claim.run.attempt.owner) return null
        return row
    }

    private fun SqlOperations.liveDefinitionVersion(automationId: String): Long? = query(
        "SELECT version FROM automation_definitions WHERE id=?",
        listOf(SqlValue.Text(automationId)),
    ) { it.long(0) }.singleOrNull()

    /**
     * A definition edited after admission keeps its new state; only the old run is closed, as an
     * explicit admission error with no session, summary or notification receipt.
     */
    private fun SqlOperations.closeStaleAgentRun(settlement: AgentSettlement, row: RowFence): Boolean {
        val owner = row.owner ?: return false
        val now = AutomationTimestamps.format(settlement.now)
        execute(
            STALE_RUN_SQL,
            listOf(
                SqlValue.Text(settlement.staleCode),
                SqlValue.Text(now),
                SqlValue.Text(now),
                SqlValue.Text(settlement.claim.run.id),
                SqlValue.Integer(settlement.claim.run.attempt.attempt.toLong()),
                SqlValue.Text(owner),
            ),
        )
        pruneHistory(row.automationId)
        return true
    }

    private fun SqlOperations.settleLiveAgentRun(settlement: AgentSettlement, fence: AgentFence, row: RowFence): Boolean {
        val markers = settlement.pendingMarker
            ?.let { pending -> mergeMarkers(settlement.delivery.markers, listOf(pending)) }
            ?: settlement.delivery.markers
        execute(
            COMPLETE_RUN_SQL,
            completionArgs(
                settlement.claim.run.id,
                settlement.claim.run.attempt.attempt,
                settlement.status,
                settlement.delivery.copy(markers = markers),
                settlement.now,
            ),
        )
        if (fence.namedSessionId != null) writeNamedSession(row.automationId, settlement, fence.namedSessionId)
        finalizeOnce(row.automationId, settlement.now)
        pruneHistory(row.automationId)
        return true
    }

    /** Frozen `updateAutomationAgentSessionId`: live named definition of this exact version, no version bump. */
    private fun SqlOperations.writeNamedSession(automationId: String, settlement: AgentSettlement, sessionId: String) {
        execute(
            "UPDATE automation_definitions SET agent_session_id=?,updated_at=? WHERE id=? AND version=? " +
                "AND action_type='agent_turn' AND session_mode='named'",
            listOf(
                SqlValue.Text(sessionId),
                SqlValue.Text(AutomationTimestamps.format(settlement.now)),
                SqlValue.Text(automationId),
                SqlValue.Integer(settlement.expectedVersion),
            ),
        )
    }

    private fun SqlOperations.cancelRun(runId: String, now: Instant): Boolean {
        val status = query(
            "SELECT status FROM automation_runs WHERE id=?",
            listOf(SqlValue.Text(runId)),
        ) { it.text(0) }.singleOrNull() ?: return false
        if (status !in setOf("queued", "running", "retrying")) return false
        execute(
            "UPDATE automation_runs SET status='cancelled',finished_at=?,next_attempt_at=NULL,lease_expires_at=NULL," +
                "retry_requested=0,updated_at=? WHERE id=? AND status IN ('queued','running','retrying')",
            listOf(
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(runId),
            ),
        )
        val automationId = query(
            "SELECT automation_id FROM automation_runs WHERE id=?",
            listOf(SqlValue.Text(runId)),
        ) { it.text(0) }.singleOrNull()
        if (automationId != null) finalizeOnce(automationId, now)
        return true
    }

    private fun fenceOwner(claim: AutomationClaim): Boolean =
        claim.run.attempt.owner != null && claim.run.status == AutomationRunStatus.RUNNING

    private data class RowFence(val attempt: Long, val status: String, val automationId: String, val owner: String?)

    private fun completionArgs(
        runId: String,
        expectedAttempt: Int,
        status: AutomationRunStatus,
        delivery: AutomationDelivery,
        now: Instant,
    ): List<SqlValue> = listOf(
        SqlValue.Text(status.sqlText),
        SqlValue.Text(delivery.markers.toJson()),
        delivery.sessionId?.let { SqlValue.Text(it) } ?: SqlValue.Null,
        delivery.summary?.let { SqlValue.Text(it) } ?: SqlValue.Null,
        delivery.error?.let { SqlValue.Text(it) } ?: SqlValue.Null,
        SqlValue.Text(AutomationTimestamps.format(now)),
        SqlValue.Text(AutomationTimestamps.format(now)),
        SqlValue.Text(runId),
        SqlValue.Integer(expectedAttempt.toLong()),
        SqlValue.Text(status.sqlText),
    )

    private fun matchesAttempt(actual: Long, expected: Int): Boolean = actual == expected.toLong()

    private fun SqlOperations.pruneHistory(automationId: String) {
        execute(
            "DELETE FROM automation_runs WHERE automation_id=? AND status NOT IN ('queued','running','retrying') " +
                "AND id NOT IN (SELECT id FROM automation_runs WHERE automation_id=? " +
                "ORDER BY created_at DESC,id DESC LIMIT 200)",
            listOf(SqlValue.Text(automationId), SqlValue.Text(automationId)),
        )
    }

    private companion object {
        val RETRYABLE_FAILURES = setOf(AutomationRunStatus.ERROR, AutomationRunStatus.TIMEOUT, AutomationRunStatus.SPAWN_ERROR)
        const val COMPLETE_RUN_SQL =
            "UPDATE automation_runs SET status=?,delivered_json=?,session_id=?,summary=?,error=?,finished_at=?," +
                "next_attempt_at=NULL,lease_expires_at=NULL,updated_at=? WHERE id=? AND attempt=? AND status IN ('running',?)"
        const val STALE_RUN_SQL =
            "UPDATE automation_runs SET status='error',delivered_json='[]',session_id=NULL,summary=NULL,error=?," +
                "finished_at=?,next_attempt_at=NULL,lease_expires_at=NULL,updated_at=? " +
                "WHERE id=? AND attempt=? AND claimed_by=? AND status='running'"
    }
}

/**
 * Disabling a definition terminalizes its queued and retrying runs in the same transaction and
 * reports the still-running ones the caller must stop.
 */
internal fun SqlOperations.cancelPending(automationId: String, now: Instant): List<String> {
    val timestamp = SqlValue.Text(AutomationTimestamps.format(now))
    execute(
        "UPDATE automation_runs SET status='cancelled',finished_at=?,next_attempt_at=NULL,updated_at=? " +
            "WHERE automation_id=? AND status IN ('queued','retrying')",
        listOf(timestamp, timestamp, SqlValue.Text(automationId)),
    )
    return query(
        "SELECT id FROM automation_runs WHERE automation_id=? AND status='running'",
        listOf(SqlValue.Text(automationId)),
    ) { it.text(0) }
}

/** Disables a consumed ONCE definition and, for a disabled definition, terminalizes its pending runs. */
internal fun SqlOperations.finalizeOnce(automationId: String, now: Instant) {
    val kind = query(
        "SELECT schedule_json FROM automation_definitions WHERE id=? AND enabled=1 AND next_run_at IS NULL " +
            "AND last_run_at IS NOT NULL",
        listOf(SqlValue.Text(automationId)),
    ) { it.text(0) }.singleOrNull() ?: return
    if (AutomationScheduleCodec.decode(kind).kind != AutomationScheduleKind.ONCE) return
    execute(
        "UPDATE automation_definitions SET enabled=0,updated_at=? WHERE id=? AND enabled=1 AND next_run_at IS NULL " +
            "AND last_run_at IS NOT NULL",
        listOf(SqlValue.Text(AutomationTimestamps.format(now)), SqlValue.Text(automationId)),
    )
}
