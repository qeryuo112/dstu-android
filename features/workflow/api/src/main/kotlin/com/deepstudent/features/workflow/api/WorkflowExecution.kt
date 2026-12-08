package com.deepstudent.features.workflow.api

import com.deepstudent.core.common.json.JsonValue

data class WorkflowRunInput(
    val kind: WorkflowTrigger,
    val triggerId: String? = null,
    val payload: JsonValue.Object = JsonValue.Object.EMPTY,
) {
    override fun toString(): String = "WorkflowRunInput(kind=$kind, triggerId=$triggerId)"
}

enum class WorkflowRunStatus { SUCCESS, FAILED }

sealed interface WorkflowNodeState {
    data object Running : WorkflowNodeState

    data class Succeeded(val value: JsonValue) : WorkflowNodeState {
        override fun toString(): String = "Succeeded"
    }

    data class Failed(val code: String) : WorkflowNodeState

    data object Skipped : WorkflowNodeState
}

data class WorkflowRunResult(val status: WorkflowRunStatus, val nodes: Map<String, WorkflowNodeState>, val code: String? = null)

sealed interface WorkflowCallResult {
    data class Success(val value: JsonValue) : WorkflowCallResult {
        override fun toString(): String = "Success"
    }

    data class Failure(val code: String) : WorkflowCallResult
}

interface WorkflowNodePorts {
    suspend fun invokeTool(nodeId: String, name: String, arguments: JsonValue.Object): WorkflowCallResult

    suspend fun invokeAgent(nodeId: String, prompt: String): WorkflowCallResult
}

fun interface WorkflowNodeObserver {
    suspend fun onState(nodeId: String, state: WorkflowNodeState)
}
