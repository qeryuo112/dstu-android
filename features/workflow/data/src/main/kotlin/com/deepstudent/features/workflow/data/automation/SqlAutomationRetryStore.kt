package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant

/** Whether a retryable failure still owes another attempt on the same run. */
internal enum class RetryDecision { FENCED, SCHEDULED, EXHAUSTED }

internal class SqlAutomationRetryStore(
    private val database: () -> SqlDatabase,
    private val runs: SqlAutomationRunStore,
    private val completion: SqlAutomationRunCompletion,
    private val logger: Logger = NoopLogger,
) {
    suspend fun retryOrFinish(claim: AutomationClaim, status: AutomationRunStatus, delivery: AutomationDelivery, now: Instant): Boolean =
        withContext(Dispatchers.IO) {
            val active = currentCoroutineContext()
            val db = database()
            db.transaction {
                active.ensureActive()
                val outcome = applyRetryOrFinish(claim, status, delivery, now)
                active.ensureActive()
                outcome
            }
        }

    /** [expectedVersion], when supplied, must still be the live definition version inside the claim. */
    suspend fun claimRetry(runId: String, owner: String, now: Instant, expectedVersion: Long? = null): AutomationClaim? =
        withContext(Dispatchers.IO) {
            val active = currentCoroutineContext()
            val db = database()
            db.transaction {
                active.ensureActive()
                val result = applyClaimRetry(runId, owner, now, expectedVersion)
                active.ensureActive()
                result
            }
        }

    suspend fun getRun(runId: String): AutomationRun? = withContext(Dispatchers.IO) {
        val db = database()
        db.readSnapshot { with(runs) { readRun(runId) } }
    }

    suspend fun retryingRuns(automationId: String): List<AutomationRun> = withContext(Dispatchers.IO) {
        val db = database()
        db.readSnapshot {
            query(
                "SELECT $RUN_COLUMNS FROM automation_runs WHERE automation_id=? AND status='retrying'",
                listOf(SqlValue.Text(automationId)),
            ) { AutomationRunMapping.decode(it) }
        }
    }

    suspend fun dueRetryIds(now: Instant): List<String> = withContext(Dispatchers.IO) {
        val db = database()
        db.readSnapshot {
            query(
                "SELECT id,next_attempt_at FROM automation_runs WHERE status='retrying' AND next_attempt_at IS NOT NULL",
                emptyList(),
            ) { it.text(0) to AutomationTimestamps.parse(it.text(1)) }
                .filter { (_, at) -> !at.isAfter(now) }
                .map { it.first }
                .sorted()
        }
    }

    suspend fun recoveryCandidates(owner: String, now: Instant): List<AutomationClaim> = withContext(Dispatchers.IO) {
        val db = database()
        db.readSnapshot {
            query(
                "SELECT $RUN_COLUMNS FROM automation_runs WHERE status='running' ORDER BY created_at ASC,id ASC",
                emptyList(),
            ) { AutomationRunMapping.decode(it) }
                .filter { run -> run.attempt.owner != owner || run.attempt.leaseExpiresAt?.isAfter(now) != true }
                .mapNotNull { run -> with(runs) { readDefinition(run.automationId) }?.let { AutomationClaim(it, run) } }
        }
    }

    private fun SqlOperations.applyRetryOrFinish(
        claim: AutomationClaim,
        status: AutomationRunStatus,
        delivery: AutomationDelivery,
        now: Instant,
    ): Boolean {
        if (status !in RETRYABLE_FAILURES) return with(completion) { completeRun(claim, status, delivery, now) }
        return when (retryDecision(this, claim, delivery, now)) {
            RetryDecision.FENCED -> false
            RetryDecision.SCHEDULED -> true
            RetryDecision.EXHAUSTED -> with(completion) { completeRun(claim, status, delivery, now) }
        }
    }

    /**
     * The single attempt/max/backoff decision, shared with the agent settlement: it schedules the
     * next attempt only while this exact attempt/owner still owns a running row and attempts remain.
     */
    internal fun retryDecision(ops: SqlOperations, claim: AutomationClaim, delivery: AutomationDelivery, now: Instant): RetryDecision =
        with(ops) {
            val row = query(
                "SELECT attempt,max_attempts,status,claimed_by,delivered_json,automation_id FROM automation_runs WHERE id=?",
                listOf(SqlValue.Text(claim.run.id)),
            ) {
                RetryRow(
                    it.long(0),
                    it.long(1),
                    it.text(2),
                    if (it.isNull(3)) null else it.text(3),
                    if (it.isNull(4)) null else it.text(4),
                    it.text(5),
                )
            }.singleOrNull() ?: return@with RetryDecision.FENCED
            if (row.attempt != claim.run.attempt.attempt.toLong() || row.status != "running" || row.owner != claim.run.attempt.owner) {
                return@with RetryDecision.FENCED
            }
            if (row.attempt >= row.maxAttempts) return@with RetryDecision.EXHAUSTED
            scheduleRetry(claim, row, delivery, now)
            RetryDecision.SCHEDULED
        }

    private fun SqlOperations.scheduleRetry(claim: AutomationClaim, row: RetryRow, delivery: AutomationDelivery, now: Instant) {
        val definition = with(runs) { readDefinition(row.automationId) }
        val backoff = definition?.draft?.options?.retryBackoffSeconds ?: 60
        val exponent = (row.attempt - 1).coerceIn(0, 10).toInt()
        val delay = minOf(backoff.toLong() * (1L shl exponent), 86_400L)
        val markers = mergeMarkers(parseMarkerJson(row.deliveredJson), delivery.markers)
        execute(
            "UPDATE automation_runs SET status='retrying',error=?,session_id=?,delivered_json=?,next_attempt_at=?," +
                "finished_at=NULL,lease_expires_at=NULL,updated_at=? WHERE id=? AND status='running' AND attempt=?",
            listOf(
                delivery.error?.let { SqlValue.Text(it) } ?: SqlValue.Null,
                delivery.sessionId?.let { SqlValue.Text(it) } ?: SqlValue.Null,
                SqlValue.Text(markers.toJson()),
                SqlValue.Text(AutomationTimestamps.format(now.plusSeconds(delay))),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(claim.run.id),
                SqlValue.Integer(row.attempt),
            ),
        )
    }

    private fun SqlOperations.applyClaimRetry(runId: String, owner: String, now: Instant, expectedVersion: Long?): AutomationClaim? {
        val row = query(
            "SELECT r.automation_id,r.attempt,r.next_attempt_at,r.retry_requested,d.enabled,d.schedule_json,d.version " +
                "FROM automation_runs r JOIN automation_definitions d ON d.id=r.automation_id " +
                "WHERE r.id=? AND r.status='retrying'",
            listOf(SqlValue.Text(runId)),
        ) {
            RetryCandidate(
                it.text(0),
                it.long(1).toInt(),
                if (it.isNull(2)) null else AutomationTimestamps.parse(it.text(2)),
                it.long(3) != 0L,
                it.long(4) != 0L,
                it.text(5),
                it.long(6),
            )
        }.singleOrNull() ?: return null
        if (!retryEligible(row, now, expectedVersion)) return null
        if (!row.enabled && !row.retryRequested) return cancelDisabled(runId, now)
        if (hasOtherActiveRun(row.automationId, runId)) return null
        return rebindRetry(row, runId, owner, now)
    }

    private fun retryEligible(row: RetryCandidate, now: Instant, expectedVersion: Long?): Boolean {
        val due = row.nextAttemptAt ?: return false
        if (due.isAfter(now)) return false
        return expectedVersion == null || row.definitionVersion == expectedVersion
    }

    private fun SqlOperations.hasOtherActiveRun(automationId: String, runId: String): Boolean = query(
        "SELECT COUNT(*) FROM automation_runs WHERE automation_id=? AND id<>? AND status IN ('queued','running')",
        listOf(SqlValue.Text(automationId), SqlValue.Text(runId)),
    ) { it.long(0) }.single() > 0L

    private fun SqlOperations.rebindRetry(row: RetryCandidate, runId: String, owner: String, now: Instant): AutomationClaim? {
        val definition = with(runs) { readDefinition(row.automationId) } ?: return null
        val lease = runs.leaseSeconds(definition)
        execute(
            "UPDATE automation_runs SET status='running',trigger_type='retry',attempt=attempt+1,claimed_by=?," +
                "claimed_at=?,lease_expires_at=?,started_at=?,finished_at=NULL,next_attempt_at=NULL,updated_at=? " +
                "WHERE id=? AND status='retrying' AND attempt=?",
            listOf(
                SqlValue.Text(owner),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(now.plusSeconds(lease))),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(runId),
                SqlValue.Integer(row.attempt.toLong()),
            ),
        )
        return AutomationClaim(definition, with(runs) { readRun(runId) } ?: return null)
    }

    private fun SqlOperations.cancelDisabled(runId: String, now: Instant): AutomationClaim? {
        execute(
            "UPDATE automation_runs SET status='cancelled',finished_at=?,next_attempt_at=NULL,lease_expires_at=NULL," +
                "updated_at=? WHERE id=? AND status='retrying'",
            listOf(
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(runId),
            ),
        )
        return null
    }

    private data class RetryRow(
        val attempt: Long,
        val maxAttempts: Long,
        val status: String,
        val owner: String?,
        val deliveredJson: String?,
        val automationId: String,
    )

    private data class RetryCandidate(
        val automationId: String,
        val attempt: Int,
        val nextAttemptAt: Instant?,
        val retryRequested: Boolean,
        val enabled: Boolean,
        val scheduleJson: String,
        val definitionVersion: Long,
    )

    private companion object {
        val RETRYABLE_FAILURES = setOf(AutomationRunStatus.ERROR, AutomationRunStatus.TIMEOUT, AutomationRunStatus.SPAWN_ERROR)
    }
}
