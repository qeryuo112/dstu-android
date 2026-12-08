package com.deepstudent.features.workflow.api

import com.deepstudent.core.common.id.TaskId
import kotlinx.coroutines.flow.Flow
import java.time.Instant

enum class WorkflowRunPhase { QUEUED, RUNNING, WAITING_APPROVAL, SUCCESS, FAILED, CANCELLED, INTERRUPTED }

data class WorkflowRunTimes(val created: Instant, val finished: Instant? = null) {
    override fun toString(): String = "WorkflowRunTimes(created=$created, finished=$finished)"
}

data class WorkflowRunRecord(
    val id: String,
    val workflowId: String,
    val revision: Long,
    val phase: WorkflowRunPhase,
    val nodeStates: Map<String, WorkflowNodeState>,
    val times: WorkflowRunTimes,
    val code: String? = null,
    val taskId: TaskId? = null,
) {
    override fun toString(): String =
        "WorkflowRunRecord(id=$id, workflowId=$workflowId, revision=$revision, phase=$phase, code=$code, taskId=$taskId)"
}

interface WorkflowOperations {
    val definitions: WorkflowStore

    fun tools(): List<String>

    suspend fun run(workflowId: String, revision: Long): WorkflowRunRecord

    suspend fun cancel(runId: String): Boolean

    suspend fun history(workflowId: String): List<WorkflowRunRecord>

    fun observe(runId: String): Flow<WorkflowRunRecord?>
}
