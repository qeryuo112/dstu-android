package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.api.AutomationToggle
import com.deepstudent.features.workflow.backend.schedule.AutomationCalendar
import com.deepstudent.features.workflow.backend.schedule.AutomationDisposition
import com.deepstudent.features.workflow.backend.schedule.AutomationDue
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

class SqlAutomationStore(
    private val database: () -> SqlDatabase,
    private val zone: () -> ZoneId,
    private val logger: Logger = NoopLogger,
) {
    suspend fun list(): List<AutomationDefinition> = withContext(Dispatchers.IO) {
        val db = database()
        db.readSnapshot {
            query(
                "SELECT ${AutomationDefinitionMapping.COLUMNS} FROM automation_definitions ORDER BY created_at ASC,id ASC",
                emptyList(),
            ) { AutomationDefinitionMapping.decode(it) }
        }
    }

    suspend fun get(id: String): AutomationDefinition? = withContext(Dispatchers.IO) {
        val db = database()
        db.readSnapshot { readDefinition(id) }
    }

    suspend fun create(draft: AutomationDraft, now: Instant): AutomationDefinition = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val active = currentCoroutineContext()
        val normalized = AutomationDefinitionMapping.normalizeDraft(draft)
        requireProfileWritable(normalized.action, normalized.agent?.trustedProfileJson, previousProfile = null)
        AutomationCalendar.validate(normalized.schedule, now, zone())
        val shaped = normalized.copy(schedule = AutomationCalendar.normalize(normalized.schedule))
        val id = "auto_" + UUID.randomUUID()
        val nextRunAt = initialNextRunAt(shaped, now)
        val db = database()
        try {
            val created = db.transaction {
                active.ensureActive()
                if (count() >= MAX_AUTOMATIONS) limitReached()
                execute(INSERT_SQL, AutomationWriteArgs.createArgs(id, shaped, nextRunAt, now))
                active.ensureActive()
                readDefinition(id) ?: notFound()
            }
            log("create", id, "success", started)
            created
        } catch (failure: Throwable) {
            logFailure("create", id, started, failure)
            throw failure
        }
    }

    suspend fun update(id: String, expectedVersion: Long, draft: AutomationDraft, now: Instant): AutomationDefinition =
        withContext(Dispatchers.IO) {
            requireVersion(expectedVersion)
            val started = System.nanoTime()
            val active = currentCoroutineContext()
            val normalized = AutomationDefinitionMapping.normalizeDraft(draft)
            val db = database()
            try {
                val updated = db.transaction {
                    active.ensureActive()
                    val result = applyUpdate(id, expectedVersion, normalized, now)
                    active.ensureActive()
                    result
                }
                log("update", id, "success", started)
                updated
            } catch (failure: Throwable) {
                logFailure("update", id, started, failure)
                throw failure
            }
        }

    suspend fun setEnabled(id: String, expectedVersion: Long, enabled: Boolean, now: Instant): AutomationToggle =
        withContext(Dispatchers.IO) {
            requireVersion(expectedVersion)
            val started = System.nanoTime()
            val active = currentCoroutineContext()
            val db = database()
            try {
                val toggle = db.transaction {
                    active.ensureActive()
                    val result = applyToggle(id, expectedVersion, enabled, now)
                    active.ensureActive()
                    result
                }
                log("setEnabled", id, if (enabled) "enabled" else "disabled", started)
                toggle
            } catch (failure: Throwable) {
                logFailure("setEnabled", id, started, failure)
                throw failure
            }
        }

    suspend fun delete(id: String, expectedVersion: Long, now: Instant) = withContext(Dispatchers.IO) {
        requireVersion(expectedVersion)
        val started = System.nanoTime()
        val active = currentCoroutineContext()
        val db = database()
        try {
            db.transaction {
                active.ensureActive()
                val current = requireCurrent(id, expectedVersion)
                if (current.draft.agent?.heartbeat == true) deleteHeartbeat()
                val activeRuns = query(
                    "SELECT COUNT(*) FROM automation_runs WHERE automation_id=? AND status IN ('queued','running','retrying')",
                    listOf(SqlValue.Text(id)),
                ) { it.long(0) }.single()
                if (activeRuns > 0L) deleteActive()
                execute(
                    "DELETE FROM automation_definitions WHERE id=? AND version=?",
                    listOf(SqlValue.Text(id), SqlValue.Integer(expectedVersion)),
                )
                active.ensureActive()
            }
            log("delete", id, "success", started)
        } catch (failure: Throwable) {
            logFailure("delete", id, started, failure)
            throw failure
        }
    }

    private val runs = SqlAutomationRunStore(database, zone, logger)
    private val completion = SqlAutomationRunCompletion(database, logger)
    private val retries = SqlAutomationRetryStore(database, runs, completion, logger)
    private val notifications = SqlAutomationNotificationStore(database)

    suspend fun claimScheduled(
        id: String,
        expectedSlot: Instant,
        owner: String,
        now: Instant,
        expectedVersion: Long? = null,
    ): AutomationClaim? = runs.claimScheduled(id, expectedSlot, owner, now, expectedVersion)

    suspend fun claimManual(id: String, expectedVersion: Long, owner: String, now: Instant): AutomationClaim =
        runs.claimManual(id, expectedVersion, owner, now)

    suspend fun listRuns(id: String, limit: Int = 50): List<AutomationRun> = runs.listRuns(id, limit)

    suspend fun finish(claim: AutomationClaim, status: AutomationRunStatus, delivery: AutomationDelivery, now: Instant): Boolean =
        completion.finish(claim, status, delivery, now)

    suspend fun cancel(runId: String, now: Instant): Boolean = completion.cancel(runId, now)

    suspend fun retryOrFinish(claim: AutomationClaim, status: AutomationRunStatus, delivery: AutomationDelivery, now: Instant): Boolean =
        retries.retryOrFinish(claim, status, delivery, now)

    suspend fun claimRetry(runId: String, owner: String, now: Instant, expectedVersion: Long? = null): AutomationClaim? =
        retries.claimRetry(runId, owner, now, expectedVersion)

    suspend fun getRun(runId: String): AutomationRun? = retries.getRun(runId)

    suspend fun finishAgent(settlement: AgentSettlement, fence: AgentFence, allowRetry: Boolean = false): Boolean =
        completion.finishAgent(settlement, fence, allowRetry, retries)

    suspend fun markDelivery(run: AutomationRun, channel: String, present: Boolean, alsoClear: String? = null): Boolean =
        notifications.markDelivery(run, channel, present, alsoClear)

    suspend fun pendingNotificationRuns(now: Instant, limit: Int = 8, automationId: String? = null): List<AutomationRun> =
        notifications.pendingNotificationRuns(now, limit, automationId)

    suspend fun nextPendingNotificationAt(automationId: String): Instant? = notifications.nextPendingNotificationAt(automationId)

    suspend fun setPendingRetryAt(run: AutomationRun, retryAt: Instant?, now: Instant): Boolean =
        notifications.setPendingRetryAt(run, retryAt, now)

    suspend fun dueRetryIds(now: Instant): List<String> = retries.dueRetryIds(now)

    suspend fun retryingRuns(id: String): List<AutomationRun> = retries.retryingRuns(id)

    suspend fun recoveryCandidates(owner: String, now: Instant): List<AutomationClaim> = retries.recoveryCandidates(owner, now)

    private fun SqlOperations.applyUpdate(
        id: String,
        expectedVersion: Long,
        normalized: AutomationDraft,
        now: Instant,
    ): AutomationDefinition {
        val previous = requireCurrent(id, expectedVersion)
        if (normalized.enabled != previous.draft.enabled) useEnableCommand()
        val scheduleChanged = normalized.schedule != previous.draft.schedule
        if (scheduleChanged) AutomationCalendar.validate(normalized.schedule, now, zone())
        val profile = requireProfileWritable(
            normalized.action,
            normalized.agent?.trustedProfileJson,
            previous.draft.agent?.trustedProfileJson,
        )
        val shaped = if (scheduleChanged) normalized.copy(schedule = AutomationCalendar.normalize(normalized.schedule)) else normalized
        val nextRunAt = when {
            !shaped.enabled -> null
            scheduleChanged -> initialNextRunAt(shaped, now)
            else -> previous.timing.nextRunAt
        }
        execute(
            UPDATE_SQL,
            AutomationWriteArgs.updateArgs(
                id,
                expectedVersion,
                shaped,
                previous.agentSessionId,
                previous.draft.agent?.trustedProfileJson,
                nextRunAt,
                now,
            ),
        )
        return readDefinition(id) ?: notFound()
    }

    private fun SqlOperations.applyToggle(id: String, expectedVersion: Long, enabled: Boolean, now: Instant): AutomationToggle {
        val previous = requireCurrent(id, expectedVersion)
        if (previous.draft.enabled == enabled) return AutomationToggle(previous, emptyList())
        val nextRunAt = if (enabled) enabledNextRunAt(previous, now) else null
        execute(
            "UPDATE automation_definitions SET enabled=?,next_run_at=?,updated_at=?,version=version+1 " +
                "WHERE id=? AND version=?",
            listOf(
                SqlValue.Integer(if (enabled) 1L else 0L),
                nextRunAt?.let { SqlValue.Text(AutomationTimestamps.format(it)) } ?: SqlValue.Null,
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(id),
                SqlValue.Integer(expectedVersion),
            ),
        )
        val running = if (enabled) emptyList() else cancelPending(id, now)
        return AutomationToggle(readDefinition(id) ?: notFound(), running)
    }

    private fun initialNextRunAt(draft: AutomationDraft, now: Instant): Instant? {
        if (!draft.enabled) return null
        return AutomationCalendar.next(draft.schedule, now, zone())
    }

    private fun enabledNextRunAt(previous: AutomationDefinition, now: Instant): Instant? {
        val schedule = previous.draft.schedule
        return if (schedule.kind == AutomationScheduleKind.ONCE) {
            val slot = AutomationCalendar.next(schedule, now, zone())
            val lastRunAt = previous.timing.lastRunAt
            if (lastRunAt != null && !lastRunAt.isBefore(slot)) null else slot
        } else {
            runCatching { AutomationCalendar.next(schedule, now, zone()) }.getOrNull()
        }
    }

    private fun SqlReadOperations.readDefinition(id: String): AutomationDefinition? = query(
        "SELECT ${AutomationDefinitionMapping.COLUMNS} FROM automation_definitions WHERE id=?",
        listOf(SqlValue.Text(id)),
    ) { AutomationDefinitionMapping.decode(it) }.singleOrNull()

    private fun SqlOperations.requireCurrent(id: String, expectedVersion: Long): AutomationDefinition {
        val current = readDefinition(id) ?: notFound()
        if (current.version != expectedVersion) conflict()
        return current
    }

    private fun SqlOperations.count(): Long = query("SELECT COUNT(*) FROM automation_definitions", emptyList()) { it.long(0) }.single()

    private fun requireProfileWritable(action: AutomationAction, requested: String?, previousProfile: String?): String? {
        if (requested != null && requested != previousProfile) profileReadOnly()
        if (action == AutomationAction.NOTIFY && requested != null) profileReadOnly()
        return previousProfile
    }

    private fun useEnableCommand(): Nothing = throw DstuException(
        DstuError.conflict("AUTOMATION_USE_ENABLE_COMMAND", "enabled must be changed through setEnabled"),
    )

    private fun profileReadOnly(): Nothing = throw DstuException(
        DstuError.unauthorized("AUTOMATION_PROFILE_READ_ONLY", "trusted profile is read-only on Android"),
    )

    private fun log(phase: String, id: String, result: String, startedNanos: Long) {
        logger.info(
            "workflow.automation",
            JsonValue.obj(
                "owner" to JsonValue.text(OWNER),
                "phase" to JsonValue.text(phase),
                "result" to JsonValue.text(result),
                "automationId" to JsonValue.text(id),
                "durationMs" to JsonValue.integer((System.nanoTime() - startedNanos) / 1_000_000L),
            ),
        )
    }

    private fun logFailure(phase: String, id: String, startedNanos: Long, failure: Throwable) {
        logger.error(
            "workflow.automation",
            (failure as? DstuException)?.error ?: DstuError.internal("AUTOMATION_FAILURE", "automation operation failed"),
            JsonValue.obj(
                "owner" to JsonValue.text(OWNER),
                "phase" to JsonValue.text(phase),
                "result" to JsonValue.text("failed"),
                "automationId" to JsonValue.text(id),
                "durationMs" to JsonValue.integer((System.nanoTime() - startedNanos) / 1_000_000L),
            ),
        )
    }

    private fun requireVersion(expectedVersion: Long) {
        if (expectedVersion <= 0L) conflict()
    }

    private fun conflict(): Nothing = throw DstuException(
        DstuError.conflict("AUTOMATION_VERSION_CONFLICT", "automation version does not match"),
    )

    private fun notFound(): Nothing = throw DstuException(
        DstuError.notFound("AUTOMATION_NOT_FOUND", "automation not found"),
    )

    private fun limitReached(): Nothing = throw DstuException(
        DstuError.validation("AUTOMATION_LIMIT_REACHED", "automation limit reached"),
    )

    private fun deleteActive(): Nothing = throw DstuException(
        DstuError.validation("AUTOMATION_DELETE_ACTIVE", "automation has active runs"),
    )

    private fun deleteHeartbeat(): Nothing = throw DstuException(
        DstuError.validation("AUTOMATION_DELETE_HEARTBEAT", "the built-in heartbeat automation cannot be deleted"),
    )

    private companion object {
        const val OWNER = "workflow.automation"
        const val MAX_AUTOMATIONS = 20L
        const val INSERT_SQL =
            "INSERT INTO automation_definitions(id,name,schedule_json,prompt,enabled,created_at,updated_at," +
                "source_session_id,last_run_at,next_run_at,action_type,heartbeat,agent_prompt,session_mode,model_id," +
                "agent_session_id,catch_up_policy,max_retries,retry_backoff_seconds,timeout_seconds,trusted_profile_json,version) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
        const val UPDATE_SQL =
            "UPDATE automation_definitions SET name=?,schedule_json=?,prompt=?,action_type=?,agent_prompt=?," +
                "session_mode=?,model_id=?,agent_session_id=?,catch_up_policy=?,max_retries=?,retry_backoff_seconds=?," +
                "timeout_seconds=?,next_run_at=?,trusted_profile_json=?,updated_at=?,version=version+1 " +
                "WHERE id=? AND version=?"
    }
}
