package com.deepstudent.features.workflow.ui

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowOperations
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowRunRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

internal fun WorkflowRunPhase.isTerminal(): Boolean = when (this) {
    WorkflowRunPhase.SUCCESS, WorkflowRunPhase.FAILED, WorkflowRunPhase.CANCELLED, WorkflowRunPhase.INTERRUPTED -> true
    WorkflowRunPhase.QUEUED, WorkflowRunPhase.RUNNING, WorkflowRunPhase.WAITING_APPROVAL -> false
}

internal data class WorkflowRunUiState(
    val busy: Boolean = false,
    val run: WorkflowRunRecord? = null,
    val history: List<WorkflowRunRecord> = emptyList(),
    val errorCode: String? = null,
)

internal class WorkflowRunUiController(private val operations: WorkflowOperations) {
    private val mutableState = MutableStateFlow(WorkflowRunUiState())
    val state: StateFlow<WorkflowRunUiState> = mutableState.asStateFlow()
    private val operationGate = AtomicBoolean(false)
    private var currentWorkflowId: String? = null

    suspend fun refresh(workflowId: String) {
        val switched = currentWorkflowId != workflowId
        currentWorkflowId = workflowId
        if (!operationGate.compareAndSet(false, true)) return
        if (switched) mutableState.update { it.copy(run = null, history = emptyList()) }
        mutableState.update { it.copy(busy = true, errorCode = null) }
        try {
            val history = operations.history(workflowId)
            val restored = history.firstOrNull { !it.phase.isTerminal() } ?: history.firstOrNull()
            mutableState.update { it.copy(busy = false, history = history, run = restored) }
        } catch (cancelled: CancellationException) {
            mutableState.update { it.copy(busy = false) }
            throw cancelled
        } catch (failure: Exception) {
            mutableState.update { it.copy(busy = false, errorCode = errorCodeOf(failure)) }
        } finally {
            operationGate.set(false)
        }
    }

    suspend fun start(definition: WorkflowDefinition) {
        if (!definition.draft.enabled) {
            mutableState.update { it.copy(errorCode = "WORKFLOW_RUN_DISABLED") }
            return
        }
        val current = currentWorkflowId
        if (current != null && current != definition.id) return
        if (!operationGate.compareAndSet(false, true)) return
        mutableState.update { it.copy(busy = true, errorCode = null) }
        try {
            val run = operations.run(definition.id, definition.revision)
            mutableState.update { it.copy(busy = false, run = run, history = historyWith(it.history, run)) }
        } catch (cancelled: CancellationException) {
            mutableState.update { it.copy(busy = false) }
            throw cancelled
        } catch (failure: Exception) {
            mutableState.update { it.copy(busy = false, errorCode = errorCodeOf(failure)) }
        } finally {
            operationGate.set(false)
        }
    }

    suspend fun watch(runId: String) {
        try {
            operations.observe(runId).collect { record ->
                if (record != null) {
                    mutableState.update { it.copy(run = record, history = historyWith(it.history, record)) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            mutableState.update { it.copy(errorCode = errorCodeOf(failure)) }
        }
    }

    suspend fun cancel(runId: String) {
        mutableState.update { it.copy(errorCode = null) }
        try {
            operations.cancel(runId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            mutableState.update { it.copy(errorCode = errorCodeOf(failure)) }
        }
    }

    private fun historyWith(history: List<WorkflowRunRecord>, record: WorkflowRunRecord): List<WorkflowRunRecord> {
        val others = history.filterNot { it.id == record.id }
        return if (record.phase.isTerminal()) listOf(record) + others else history
    }

    private fun errorCodeOf(failure: Exception): String = if (failure is DstuException) failure.error.code else "WORKFLOW_IO_FAILED"
}
