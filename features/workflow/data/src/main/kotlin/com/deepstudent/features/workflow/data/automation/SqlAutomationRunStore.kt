package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.backend.schedule.AutomationCalendar
import com.deepstudent.features.workflow.backend.schedule.AutomationDisposition
import com.deepstudent.features.workflow.backend.schedule.AutomationDue
import com.deepstudent.features.workflow.backend.schedule.AutomationSlot
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** Admits scheduled and manual runs and owns the read side of the ledger. Terminal transitions live in [SqlAutomationRunCompletion]. */
internal class SqlAutomationRunStore(
    private val database: () -> SqlDatabase,
    private val zone: () -> ZoneId,
    private val logger: Logger = NoopLogger,
) {
    suspend fun claimScheduled(
        id: String,
        expectedSlot: Instant,
        owner: String,
        now: Instant,
        expectedVersion: Long? = null,
    ): AutomationClaim? = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val active = currentCoroutineContext()
        val db = database()
        try {
            val claim = db.transaction {
                active.ensureActive()
                val result = scheduleClaim(id, expectedSlot, owner, now, expectedVersion)
                active.ensureActive()
                result
            }
            if (claim != null) AutomationOpLog.info(logger, "claimScheduled", id, claim.run.status.name.lowercase(), started)
            claim
        } catch (failure: Throwable) {
            AutomationOpLog.failure(logger, "claimScheduled", id, started, failure)
            throw failure
        }
    }

    suspend fun claimManual(id: String, expectedVersion: Long, owner: String, now: Instant): AutomationClaim = withContext(Dispatchers.IO) {
        requireVersion(expectedVersion)
        val started = System.nanoTime()
        val active = currentCoroutineContext()
        val db = database()
        try {
            val claim = db.transaction {
                active.ensureActive()
                val definition = requireCurrent(id, expectedVersion)
                if (hasActiveRun(id, excludingRunId = null)) runAlreadyActive()
                val runId = "run_" + UUID.randomUUID()
                execute(INSERT_RUN_SQL, AutomationWriteArgs.manualRunArgs(runId, definition, owner, now))
                active.ensureActive()
                val stored = readRun(runId) ?: notFound()
                AutomationClaim(readDefinition(id) ?: notFound(), stored)
            }
            AutomationOpLog.info(logger, "claimManual", id, "running", started)
            claim
        } catch (failure: Throwable) {
            AutomationOpLog.failure(logger, "claimManual", id, started, failure)
            throw failure
        }
    }

    suspend fun listRuns(id: String, limit: Int = 50): List<AutomationRun> = withContext(Dispatchers.IO) {
        val bounded = limit.coerceIn(1, 200)
        val db = database()
        db.readSnapshot {
            query(
                "SELECT $RUN_COLUMNS FROM automation_runs WHERE automation_id=? ORDER BY created_at DESC,id DESC LIMIT ?",
                listOf(SqlValue.Text(id), SqlValue.Integer(bounded.toLong())),
            ) { AutomationRunMapping.decode(it) }
        }
    }

    private fun SqlOperations.scheduleClaim(
        id: String,
        expectedSlot: Instant,
        owner: String,
        now: Instant,
        expectedVersion: Long?,
    ): AutomationClaim? {
        val definition = readEnabledDefinition(id) ?: return null
        if (!scheduleMatches(definition, expectedSlot, expectedVersion)) return null
        if (hasActiveRun(id, excludingRunId = null)) return null
        val due = AutomationDue.plan(definition.draft.schedule, definition.draft.options.catchUp, expectedSlot, now, zone())
        val slot = due.slots.firstOrNull() ?: pinnedOnceSlot(definition, expectedSlot, now) ?: return null
        val runId = "run_" + UUID.randomUUID()
        persistScheduledClaim(id, definition, slot, due.next, runId, owner, now)
        return AutomationClaim(readDefinition(id) ?: notFound(), readRun(runId) ?: notFound())
    }

    private fun SqlOperations.persistScheduledClaim(
        id: String,
        definition: AutomationDefinition,
        slot: AutomationSlot,
        dueNext: Instant?,
        runId: String,
        owner: String,
        now: Instant,
    ) {
        val nextRunAt = nextAfterClaim(definition, slot.instant, dueNext, now)
        execute(
            "UPDATE automation_definitions SET last_run_at=?,next_run_at=?,updated_at=? WHERE id=? AND enabled=1",
            listOf(
                SqlValue.Text(AutomationTimestamps.format(slot.instant)),
                optionalTimestamp(nextRunAt),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(id),
            ),
        )
        execute(INSERT_RUN_SQL, AutomationWriteArgs.scheduledRunArgs(runId, definition, slot.instant, slot.disposition, owner, now))
        if (slot.disposition == AutomationDisposition.SKIP) finalizeOnce(id, now)
    }

    /** The slot and, when supplied, the admitted definition version must both still match. */
    private fun scheduleMatches(definition: AutomationDefinition, expectedSlot: Instant, expectedVersion: Long?): Boolean =
        (expectedVersion == null || definition.version == expectedVersion) && definition.timing.nextRunAt == expectedSlot

    private fun pinnedOnceSlot(definition: AutomationDefinition, expectedSlot: Instant, now: Instant): AutomationSlot? {
        if (definition.draft.schedule.kind != AutomationScheduleKind.ONCE) return null
        val late = java.time.Duration.between(expectedSlot, now).toMillis() > SKIP_LATENESS_MILLIS
        val skip = late && definition.draft.options.catchUp == AutomationCatchUp.SKIP
        return AutomationSlot(expectedSlot, if (skip) AutomationDisposition.SKIP else AutomationDisposition.RUN)
    }

    private fun nextAfterClaim(definition: AutomationDefinition, slot: Instant, dueNext: Instant?, now: Instant): Instant? {
        if (definition.draft.schedule.kind == AutomationScheduleKind.ONCE) return null
        val allPolicy = definition.draft.options.catchUp == AutomationCatchUp.CATCH_UP_ALL
        return if (allPolicy) AutomationCalendar.next(definition.draft.schedule, slot, zone()) else dueNext
    }

    private fun SqlReadOperations.readEnabledDefinition(id: String): AutomationDefinition? = query(
        "SELECT ${AutomationDefinitionMapping.COLUMNS} FROM automation_definitions WHERE id=? AND enabled=1",
        listOf(SqlValue.Text(id)),
    ) { AutomationDefinitionMapping.decode(it) }.singleOrNull()

    internal fun SqlOperations.hasActiveRun(id: String, excludingRunId: String?): Boolean {
        val row = if (excludingRunId == null) {
            query(
                "SELECT COUNT(*) FROM automation_runs WHERE automation_id=? AND status IN ('queued','running','retrying')",
                listOf(SqlValue.Text(id)),
            ) { it.long(0) }
        } else {
            query(
                "SELECT COUNT(*) FROM automation_runs WHERE automation_id=? AND status IN ('queued','running','retrying') AND id<>?",
                listOf(SqlValue.Text(id), SqlValue.Text(excludingRunId)),
            ) { it.long(0) }
        }
        return row.single() > 0L
    }

    internal fun SqlReadOperations.readRun(runId: String): AutomationRun? = query(
        "SELECT $RUN_COLUMNS FROM automation_runs WHERE id=?",
        listOf(SqlValue.Text(runId)),
    ) { AutomationRunMapping.decode(it) }.singleOrNull()

    internal fun leaseSeconds(definition: AutomationDefinition): Long =
        definition.draft.options.timeoutSeconds.toLong() + LEASE_GRACE_SECONDS

    internal fun SqlReadOperations.readDefinition(id: String): AutomationDefinition? = query(
        "SELECT ${AutomationDefinitionMapping.COLUMNS} FROM automation_definitions WHERE id=?",
        listOf(SqlValue.Text(id)),
    ) { AutomationDefinitionMapping.decode(it) }.singleOrNull()

    private fun SqlOperations.requireCurrent(id: String, expectedVersion: Long): AutomationDefinition {
        val current = readDefinition(id) ?: notFound()
        if (current.version != expectedVersion) versionConflict()
        return current
    }

    private fun optionalTimestamp(value: Instant?): SqlValue =
        value?.let { SqlValue.Text(AutomationTimestamps.format(it)) } ?: SqlValue.Null

    private fun requireVersion(expectedVersion: Long) {
        if (expectedVersion <= 0L) versionConflict()
    }

    private fun runAlreadyActive(): Nothing = throw DstuException(
        DstuError.conflict("AUTOMATION_RUN_ALREADY_ACTIVE", "automation already has an active run"),
    )

    private fun versionConflict(): Nothing = throw DstuException(
        DstuError.conflict("AUTOMATION_VERSION_CONFLICT", "automation version does not match"),
    )

    private fun notFound(): Nothing = throw DstuException(
        DstuError.notFound("AUTOMATION_NOT_FOUND", "automation not found"),
    )

    private companion object {
        const val LEASE_GRACE_SECONDS = 60L
        const val SKIP_LATENESS_MILLIS = 30_000L
        const val INSERT_RUN_SQL =
            "INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,attempt," +
                "max_attempts,claimed_by,claimed_at,lease_expires_at,started_at,finished_at,next_attempt_at,session_id," +
                "delivered_json,summary,error,created_at,updated_at,retry_requested) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
    }
}
