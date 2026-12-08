package com.deepstudent.app.scheduling.automation

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationToggle
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

interface AutomationWakeupPort {
    /**
     * Idempotent registration of the next wake for [id]. `at` is the exact business instant; the
     * platform schedules no earlier than now. Never removes a live trigger here.
     */
    suspend fun enqueue(id: ScheduleId, occurrence: OccurrenceNo, at: Instant)

    /** Drops every platform work item for [id]; only call after a durable close. */
    suspend fun cancelAll(id: ScheduleId)
}

data class AutomationActionOutcome(val status: AutomationRunStatus, val delivery: AutomationDelivery, val retryable: Boolean = false)

/**
 * One automation action. [admitted] is the durable pre-claim guard: an action that answers `false` for
 * the current definition version must not consume a run, a scheduled slot or a platform wake.
 */
fun interface AutomationActionPort {
    suspend fun perform(claim: AutomationClaim): AutomationActionOutcome

    /**
     * Whether this exact definition version may be claimed now. The default keeps notify-only actions
     * unchanged; a version-bound action refuses before any durable write.
     */
    suspend fun admitted(definition: AutomationDefinition): Boolean = true

    /**
     * Terminal receipt for one already-finished run, using the same run-stable tag as its own channel.
     * Returns whether the OS notification was really delivered; the default is "no channel here".
     */
    suspend fun notifyTerminal(runId: String, title: String, body: String): Boolean = false
}

/**
 * Owns automation scheduling for the app: durable state stays in [SqlAutomationStore]; this class
 * derives wake keys, drives claims through [AutomationActionPort], and re-plans wakes after every
 * disposition from the freshly read plan.
 */
class MainAutomationSchedules(
    private val store: SqlAutomationStore,
    private val wake: AutomationWakeupPort,
    private val actions: AutomationActionPort,
    private val clock: WallClock,
    private val zone: () -> ZoneId,
    private val owner: String,
    private val scope: CoroutineScope,
) {
    private val gate = Mutex()
    private val execution = AutomationExecution(scope)
    private val notices by lazy { AutomationNotices(store, actions, clock) }
    private val settlement by lazy { AutomationAgentSettlement(store, clock, actions) }
    private val runner = AutomationActionRunner(store, actions, clock, execution, ::remember, settlement)
    private val known = ConcurrentHashMap<String, String>()

    suspend fun list(): List<AutomationDefinition> = store.list()

    /** The live definition of exactly this id, as the durable owner sees it right now. */
    suspend fun get(id: String): AutomationDefinition? = store.get(id)

    suspend fun listRuns(id: String, limit: Int = 50): List<AutomationRun> = store.listRuns(id, limit)

    /**
     * Startup-only reconciliation after the runtime owns the process lock. Releases runs left
     * RUNNING by a different owner with the existing attempt/owner fence as INTERRUPTED; never
     * replays them, fabricates outcomes or touches the current owner's runs.
     */
    suspend fun recoverInterrupted(): Int {
        val now = clock.now()
        var count = 0
        for (claim in store.recoveryCandidates(owner, now)) {
            if (claim.run.attempt.owner == owner) continue
            val delivery = claim.run.delivery.copy(error = INTERRUPTED)
            val accepted = runCatching {
                store.finish(claim, AutomationRunStatus.ERROR, delivery, now)
            }.getOrElse { failure ->
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                false
            }
            if (accepted) count += 1
        }
        return count
    }

    suspend fun create(draft: AutomationDraft): AutomationDefinition {
        val created = store.create(draft, clock.now())
        replan(created.id)
        return created
    }

    suspend fun update(id: String, expectedVersion: Long, draft: AutomationDraft): AutomationDefinition {
        val updated = store.update(id, expectedVersion, draft, clock.now())
        replan(id)
        return updated
    }

    suspend fun setEnabled(id: String, expectedVersion: Long, enabled: Boolean): AutomationToggle {
        val toggle = store.setEnabled(id, expectedVersion, enabled, clock.now())
        if (!enabled) {
            // The store only closes queued/retrying rows and hands back RUNNING ids: fence each one
            // durably through the same path as cancel(runId), then stop and await only that Job.
            toggle.runningRunIds.forEach { cancel(it) }
            wake.cancelAll(scheduleId(id))
        }
        replan(id)
        return toggle
    }

    suspend fun delete(id: String, expectedVersion: Long) {
        store.delete(id, expectedVersion, clock.now())
        val executionId = scheduleId(id)
        // The execution key and its receipt key belong to this automation; nothing else is cancelled.
        wake.cancelAll(executionId)
        wake.cancelAll(AutomationNotices.receiptId(executionId))
        known.values.remove(id)
    }

    suspend fun runNow(id: String, expectedVersion: Long): ScheduledWorkOutcome {
        remember(id)
        // Manual dispatch admits exactly the version the caller saw; nothing durable happens otherwise.
        val current = store.get(id) ?: throw DstuException(DstuError.notFound(AUTOMATION_NOT_FOUND, "automation not found"))
        if (current.version != expectedVersion) throw versionConflict()
        admit(current)
        val claim = store.claimManual(id, expectedVersion, owner, clock.now())
        return try {
            runner.execute(claim)
        } finally {
            // Registered retry state must get its own wake; an ordinary success leaves the slot alone.
            replan(id)
        }
    }

    /**
     * Durably starts one admitted manual run and hands its identity back to the caller. The claim and the
     * Job registration happen inside the same non-cancellable handoff, so a caller that leaves right after
     * the receipt keeps a real RUNNING attempt behind: only this process scope or [cancel] stops it.
     *
     * Refusals are the same durable fences as [runNow]: a missing/edited definition, a version this device
     * never allowed, or an already active run writes nothing and reads no slot.
     */
    suspend fun startNow(id: String, expectedVersion: Long): String {
        remember(id)
        if (!execution.accepts()) throw CancellationException("automation scope is stopped")
        // Admission is read and checked while the caller can still be cancelled; nothing durable yet.
        val current = store.get(id) ?: throw DstuException(DstuError.notFound(AUTOMATION_NOT_FOUND, "automation not found"))
        if (current.version != expectedVersion) throw versionConflict()
        admit(current)
        currentCoroutineContext().ensureActive()
        // The claim, its OCC and the Job registration are one short handoff: a caller that leaves right
        // after the receipt still leaves either a registered action or no RUNNING attempt at all.
        val runId = withContext(NonCancellable) {
            val claim = store.claimManual(id, expectedVersion, owner, clock.now())
            runner.startManual(claim) { replan(claim.run.automationId) }
        }
        return runId
    }

    suspend fun cancel(runId: String): Boolean {
        val cancelled = store.cancel(runId, clock.now())
        // The same Job this owner registered for the run: cancel waits for the real action to stop.
        execution.cancelAndJoin(runId)
        return cancelled
    }

    suspend fun replanAll() {
        store.list().forEach { definition ->
            remember(definition.id)
            replan(definition.id)
        }
    }

    /**
     * Plans the next live wake; KEEP semantics make repeated calls harmless. Without admission for the
     * current AGENT_TURN version, only its execution wake is cancelled: the stored slot and any receipt
     * remain independent of admission.
     */
    suspend fun replan(id: String) {
        val definition = store.get(id)
        if (definition != null) remember(id)
        if (definition == null) {
            // A missing definition is not a close: never remove platform work from a plain replan.
            return
        }
        val executionId = scheduleId(id)
        // A finished run's receipt is a fact of that run: it must be planned even for a definition that
        // is now disabled or no longer allowed on this device, and it never runs the agent again.
        notices.plan(id, executionId, wake)
        if (!actions.admitted(definition)) {
            // The execution wake can no longer do anything here; drop only that key, never the receipt.
            wake.cancelAll(executionId)
            return
        }
        val next = nextWake(definition) ?: return
        wake.enqueue(executionId, occurrenceOf(next), next)
    }

    private suspend fun nextWake(definition: AutomationDefinition): Instant? {
        if (!definition.draft.enabled) {
            return store.retryingRuns(definition.id)
                .filter { it.attempt.retryRequested }
                .mapNotNull { it.times.nextAttemptAt }
                .minOrNull()
        }
        val retries = store.retryingRuns(definition.id).mapNotNull { it.times.nextAttemptAt }.minOrNull()
        return listOfNotNull(definition.timing.nextRunAt, retries).minOrNull()
    }

    /**
     * The gate only fences the claim and job registration; actions run outside it so a user cancel
     * or disable can abort the child job without waiting for another worker.
     */
    suspend fun runWorker(request: ScheduledWorkRequest): ScheduledWorkOutcome {
        // A receipt key is not an automation id: it may only settle already-finished runs, never claim.
        receiptOwner(request.scheduleId)?.let { id ->
            return try {
                notices.run(id, request.occurrence)
            } finally {
                // Whatever this pass left behind (a refusal's +5 minutes) gets its own next token.
                notices.plan(id, scheduleId(id), wake)
            }
        }
        val id = definitionFor(request.scheduleId) ?: return ScheduledWorkOutcome.Done
        val plan: WorkerPlan = gate.withLock { planWorker(id, request) }
        val result = try {
            when {
                plan.claim != null -> runner.execute(plan.claim)
                plan.chain != null -> runDueChain(plan.chain)
                else -> ScheduledWorkOutcome.Done
            }
        } finally {
            replan(id)
        }
        return result
    }

    private suspend fun planWorker(id: String, request: ScheduledWorkRequest): WorkerPlan {
        val definition = readDefinitionFor(id)
        if (definition == null) return WorkerPlan.Stop
        val occurrenceAt = Instant.ofEpochMilli(request.occurrence.value)
        val retryDue = dueRetryFor(definition, occurrenceAt)
        if (retryDue != null) return planRetry(definition, retryDue)
        return planScheduled(definition, request, occurrenceAt)
    }

    private suspend fun planRetry(definition: AutomationDefinition, retry: AutomationRun): WorkerPlan {
        if (clock.now().isBefore(retry.times.nextAttemptAt!!)) return WorkerPlan.Stop
        if (!actions.admitted(definition)) return WorkerPlan.Stop
        val claim = store.claimRetry(retry.id, owner, clock.now(), definition.version)
        return if (claim != null) WorkerPlan(claim = claim) else WorkerPlan.Stop
    }

    private suspend fun planScheduled(definition: AutomationDefinition, request: ScheduledWorkRequest, at: Instant): WorkerPlan {
        val next = definition.timing.nextRunAt
        if (!definition.draft.enabled || next == null) return WorkerPlan.Stop
        if (request.occurrence.value != next.toEpochMilli()) return WorkerPlan.Stop
        if (clock.now().isBefore(next)) return WorkerPlan.Stop
        // A version nobody allowed on this device must stop before a claim consumes the slot.
        if (!actions.admitted(definition)) return WorkerPlan.Stop
        return WorkerPlan(chain = definition.id)
    }

    private suspend fun readDefinitionFor(id: String): AutomationDefinition? = store.get(id)

    private class WorkerPlan(val claim: AutomationClaim? = null, val chain: String? = null) {
        companion object {
            val Stop = WorkerPlan()
        }
    }

    private suspend fun dueRetryFor(definition: AutomationDefinition, at: Instant): AutomationRun? = store.retryingRuns(definition.id)
        .filter { (definition.draft.enabled || it.attempt.retryRequested) && !(it.times.nextAttemptAt ?: Instant.MAX).isAfter(at) }
        .minByOrNull { it.times.nextAttemptAt ?: Instant.MAX }

    private suspend fun runDueChain(id: String): ScheduledWorkOutcome {
        var outcome: ScheduledWorkOutcome = ScheduledWorkOutcome.Done
        for (pass in 0 until MAX_CATCH_UP) {
            val definition = store.get(id) ?: return outcome
            val slot = definition.timing.nextRunAt ?: return outcome
            if (!definition.draft.enabled || clock.now().isBefore(slot)) return outcome
            outcome = claimAndExecute(definition) ?: return outcome
            if (outcome != ScheduledWorkOutcome.Done) return outcome
        }
        return outcome
    }

    /** One admitted slot claim; `null` stops the catch-up chain without changing the slot. */
    private suspend fun claimAndExecute(definition: AutomationDefinition): ScheduledWorkOutcome? {
        if (!actions.admitted(definition)) return null
        val slot = definition.timing.nextRunAt ?: return null
        val claim = gate.withLock {
            store.claimScheduled(definition.id, slot, owner, clock.now(), definition.version)
        } ?: return null
        if (claim.run.status == AutomationRunStatus.SKIPPED) return null
        return runner.execute(claim)
    }

    /** Guard for callers that need the refusal as an exception instead of a quiet stop. */
    private suspend fun admit(definition: AutomationDefinition) {
        if (!actions.admitted(definition)) throw DstuException(agentModelRequired())
    }

    private fun versionConflict(): DstuException = DstuException(
        DstuError.conflict("AUTOMATION_VERSION_CONFLICT", "automation version does not match"),
    )

    fun scheduleId(id: String): ScheduleId = ScheduleId.parse(PREFIX + hash(id))

    private fun occurrenceOf(at: Instant): OccurrenceNo = OccurrenceNo.positive(at.toEpochMilli().coerceAtLeast(1))

    /**
     * Transitional read used **only** by the existing component tests that predate the receipt Worker.
     * Production paths deliver through [runWorker] with a receipt key; remove this with those tests.
     */
    internal suspend fun deliverPendingNotifications(limit: Int = 8): Int = notices.deliverPending(limit)

    /** The automation id when [scheduleId] is this domain's receipt key for a stored definition. */
    private suspend fun receiptOwner(scheduleId: ScheduleId): String? {
        val execution = AutomationNotices.executionId(scheduleId) ?: return null
        val id = definitionFor(execution) ?: return null
        // The receipt key must be the canonical one for that automation, not a forged suffix.
        return id.takeIf { this.scheduleId(it) == execution }
    }

    internal suspend fun definitionFor(scheduleId: ScheduleId): String? {
        enrichFromStore()
        return known[scheduleId.value]
    }

    private suspend fun enrichFromStore() {
        store.list().forEach { remember(it.id) }
    }

    private fun remember(id: String) {
        known[PREFIX + hash(id)] = id
    }

    private fun hash(id: String): String =
        MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        const val PREFIX = "a325."
        private const val MAX_CATCH_UP = 5
        private const val INTERRUPTED = "AUTOMATION_INTERRUPTED"
        const val ADMISSION_STALE = "AUTOMATION_ADMISSION_STALE"
        const val ACTION_FAILED = "AUTOMATION_ACTION_FAILED"
        const val AUTOMATION_NOT_FOUND = "AUTOMATION_NOT_FOUND"

        fun isAutomationSchedule(id: ScheduleId): Boolean = id.value.startsWith(PREFIX)

        fun agentModelRequired(): DstuError = DstuError.unavailable("WORKFLOW_AGENT_MODEL_REQUIRED", "no agent model is bound")
    }
}
