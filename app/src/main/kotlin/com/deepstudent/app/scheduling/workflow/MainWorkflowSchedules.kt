package com.deepstudent.app.scheduling.workflow

import android.content.Context
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowOperations
import com.deepstudent.features.workflow.api.WorkflowPlan
import com.deepstudent.features.workflow.api.WorkflowPlanDraft
import com.deepstudent.features.workflow.api.WorkflowPlanSlot
import com.deepstudent.features.workflow.api.WorkflowPlanningOperations
import com.deepstudent.features.workflow.api.WorkflowRunInput
import com.deepstudent.features.workflow.api.WorkflowRunRecord
import com.deepstudent.features.workflow.api.WorkflowStore
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.data.plans.SqlWorkflowPlans
import com.deepstudent.features.workflow.data.runs.SqlWorkflowRuns
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.RuntimeWorkScheduler
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant

/**
 * Narrow App bridge for local graph plans: durable plan rows in workflow.db, WorkManager tokens
 * using the existing runtime worker, and durable run creation before acknowledgement.
 * The same instance is shared by UI planning and worker admission. Timing is best effort,
 * not exact-alarm or vendor background guarantees.
 */
internal class MainWorkflowSchedules(
    context: Context,
    private val plans: SqlWorkflowPlans,
    private val runs: SqlWorkflowRuns,
    private val work: RuntimeWorkScheduler,
    private val now: () -> Instant = Instant::now,
) {
    private val appContext = context.applicationContext
    private val admission = Mutex()

    /**
     * Workspace-facing operations. Graph definition update/delete are wrapped in the same
     * admission mutex: durable OCC first, then reconcile that graph's plans/tokens.
     */
    val workflows: WorkflowOperations = object : WorkflowOperations by runs {
        override val definitions: WorkflowStore = object : WorkflowStore by runs.definitions {
            override suspend fun update(id: String, expectedRevision: Long, draft: WorkflowDraft, at: Instant): WorkflowDefinition =
                admission.withLock {
                    runs.definitions.update(id, expectedRevision, draft, at).also { reconcileGraph(id) }
                }

            override suspend fun delete(id: String, expectedRevision: Long): Unit = admission.withLock {
                runs.definitions.delete(id, expectedRevision)
                reconcileGraph(id)
            }
        }
    }

    private suspend fun reconcileGraph(workflowId: String) {
        plans.list().filter { it.draft.workflowId == workflowId }.forEach { plan ->
            val next = plan.nextAt ?: return@forEach
            if (plan.draft.enabled && plans.eligible(plan.id)) {
                enqueueSafely(plan, "graph_update")
            } else {
                cancelQuietly(scheduleId(plan.id), next.toEpochMilli())
            }
        }
    }

    /** The only planning facade; UI and workers share this instance's admission mutex. */
    val planning: WorkflowPlanningOperations = WorkflowPlanningOperations(
        list = { plans.list() },
        create = { draft, at -> createPlan(draft, at) },
        update = { id, revision, draft, at -> updatePlan(id, revision, draft, at) },
        delete = { id, revision -> deletePlan(id, revision) },
    )

    private suspend fun createPlan(draft: WorkflowPlanDraft, at: Instant): WorkflowPlan = admission.withLock {
        val created = plans.create(draft, at)
        if (created.draft.enabled && created.nextAt != null) enqueue(created)
        created
    }

    private suspend fun updatePlan(id: String, revision: Long, draft: WorkflowPlanDraft, at: Instant): WorkflowPlan = admission.withLock {
        val old = plans.get(id) ?: return@withLock plans.update(id, revision, draft, at)
        val updated = plans.update(id, revision, draft, at)
        val oldOccurrence = old.nextAt?.toEpochMilli()
        val newOccurrence = updated.nextAt?.toEpochMilli()
        if (oldOccurrence != null && (oldOccurrence != newOccurrence || !updated.draft.enabled)) {
            cancelQuietly(scheduleId(id), oldOccurrence)
        }
        if (updated.draft.enabled && newOccurrence != null) enqueue(updated)
        updated
    }

    private suspend fun deletePlan(id: String, revision: Long): Unit = admission.withLock {
        val old = plans.get(id) ?: return@withLock plans.delete(id, revision)
        plans.delete(id, revision)
        old.nextAt?.let { cancelQuietly(scheduleId(id), it.toEpochMilli()) }
    }

    suspend fun replan(reason: String) {
        admission.withLock {
            plans.list().forEach { plan ->
                val next = plan.nextAt ?: return@forEach
                if (plan.draft.enabled && plans.eligible(plan.id)) {
                    enqueueSafely(plan, reason)
                } else {
                    cancelQuietly(scheduleId(plan.id), next.toEpochMilli())
                }
            }
        }
        log("replan", "done", detail = reason)
    }

    private suspend fun enqueue(plan: WorkflowPlan): ScheduleId {
        val next = checkNotNull(plan.nextAt)
        val id = scheduleId(plan.id)
        work.enqueueOneTime(id, OccurrenceNo(next.toEpochMilli()), next)
        return id
    }

    /** A platform failure is logged and skipped; cancellation always propagates out of replan. */
    private suspend fun enqueueSafely(plan: WorkflowPlan, reason: String) {
        try {
            enqueue(plan)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            log("replan", "platform_failed", plan.id, reason)
        }
    }

    private suspend fun cancelQuietly(id: ScheduleId, occurrenceMillis: Long) {
        try {
            work.cancelOneTime(id, OccurrenceNo(occurrenceMillis))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            log("cancel", "platform_failed")
        }
    }

    /** Returns null when the request is not a graph schedule; the note scheduler handles it. */
    suspend fun runWorker(request: ScheduledWorkRequest): ScheduledWorkOutcome? {
        if (!request.scheduleId.value.startsWith(PREFIX)) return null
        return admission.withLock { runGraphWorker(request) }
    }

    private suspend fun runGraphWorker(request: ScheduledWorkRequest): ScheduledWorkOutcome {
        val planId = resolvePlanId(request.scheduleId) ?: return ScheduledWorkOutcome.Done
        val plan = plans.get(planId) ?: return ScheduledWorkOutcome.Done
        if (!plan.draft.enabled) return ScheduledWorkOutcome.Done
        val expectedAt = plan.nextAt ?: return ScheduledWorkOutcome.Done
        if (request.occurrence.value != expectedAt.toEpochMilli()) return ScheduledWorkOutcome.Done
        val slot = plans.due(planId, expectedAt, now()) ?: return ScheduledWorkOutcome.Done
        if (slot.skipped) {
            plans.acknowledge(slot)
            return advance(planId)
        }
        return executeSlot(plan, slot)
    }

    private suspend fun executeSlot(plan: WorkflowPlan, slot: WorkflowPlanSlot): ScheduledWorkOutcome {
        // A durable run commit (queued or waiting for approval) is already accepted; never wait in
        // admission and never let WorkManager retry duplicate the same occurrence.
        startRun(plan, slot) ?: return ScheduledWorkOutcome.Retry
        plans.acknowledge(slot)
        return advance(plan.id)
    }

    private suspend fun startRun(plan: WorkflowPlan, slot: WorkflowPlanSlot): WorkflowRunRecord? = try {
        runs.start(
            plan.draft.workflowId,
            slot.graphRevision,
            WorkflowRunInput(WorkflowTrigger.SCHEDULE, plan.draft.triggerId),
            slot.occurrenceKey,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun advance(planId: String): ScheduledWorkOutcome {
        val refreshed = plans.get(planId) ?: return ScheduledWorkOutcome.Done
        val next = refreshed.nextAt ?: return ScheduledWorkOutcome.Done
        if (refreshed.draft.enabled) enqueue(refreshed)
        return ScheduledWorkOutcome.Done
    }

    fun scheduleId(planId: String): ScheduleId = ScheduleId.parse(PREFIX + Digests.sha256HexUtf8(planId))

    private suspend fun resolvePlanId(id: ScheduleId): String? {
        val hash = id.value.removePrefix(PREFIX)
        return plans.list().firstOrNull { Digests.sha256HexUtf8(it.id) == hash }?.id
    }

    private fun log(stage: String, result: String, planId: String? = null, detail: String? = null) {
        val fields = JsonValue.Object.Builder()
            .put("owner", JsonValue.text("app.workflow"))
            .put("stage", JsonValue.text(stage))
            .put("result", JsonValue.text(result))
        planId?.let { fields.put("planId", JsonValue.text(it)) }
        detail?.let { fields.put("detail", JsonValue.text(it)) }
        try {
            com.deepstudent.app.storage.AndroidOperationLogger.log(
                LogRecord(LogLevel.INFO, "workflow.schedule", fields = fields.build()),
            )
        } catch (_: Exception) {
            // Diagnostics never change scheduling state.
        }
    }

    companion object {
        const val PREFIX = "g325."

        fun isGraphSchedule(id: ScheduleId): Boolean = id.value.startsWith(PREFIX)
    }
}
