package com.deepstudent.features.workflow.api

import java.time.Instant

data class WorkflowPlanDraft(
    val workflowId: String,
    val triggerId: String,
    val schedule: AutomationSchedule,
    val catchUp: AutomationCatchUp,
    val enabled: Boolean,
)

data class WorkflowPlan(
    val id: String,
    val revision: Long,
    val draft: WorkflowPlanDraft,
    val nextAt: Instant?,
    val lastAt: Instant?,
    val skipped: Boolean = false,
)

data class WorkflowPlanSlot(
    val plan: WorkflowPlan,
    val graphRevision: Long,
    val scheduledFor: Instant,
    val nextAt: Instant?,
    val skipped: Boolean,
    val occurrenceKey: String,
)

/** Narrow planning facade for the workspace UI; no runtime or scheduler access. */
data class WorkflowPlanningOperations(
    val list: suspend () -> List<WorkflowPlan>,
    val create: suspend (WorkflowPlanDraft, Instant) -> WorkflowPlan,
    val update: suspend (String, Long, WorkflowPlanDraft, Instant) -> WorkflowPlan,
    val delete: suspend (String, Long) -> Unit,
)
