package com.deepstudent.features.workflow.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowOperations
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowRunRecord
import kotlinx.coroutines.launch

internal fun savedDefinitionFor(definitions: List<WorkflowDefinition>, editor: WorkflowEditorDraft): WorkflowDefinition? {
    val saved = definitions.firstOrNull { it.id == editor.id } ?: return null
    val aligned = saved.revision == editor.revision &&
        saved.draft.name == editor.name.trim() &&
        saved.draft.description == editor.description &&
        saved.draft.enabled == editor.enabled &&
        saved.draft.graph == editor.graph
    return saved.takeIf { aligned }
}

internal fun canRunSaved(saved: WorkflowDefinition?, saving: Boolean, busy: Boolean, run: WorkflowRunRecord?): Boolean =
    saved != null && saved.draft.enabled && !saving && !busy && run?.phase?.isTerminal() != false

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun WorkflowRunSection(
    definitions: List<WorkflowDefinition>,
    editor: WorkflowEditorDraft,
    saving: Boolean,
    operations: WorkflowOperations?,
    onOpenApprovals: () -> Unit,
) {
    if (operations == null) return
    val runController = remember(operations, editor.id) { WorkflowRunUiController(operations) }
    val runState by runController.state.collectAsState()
    LaunchedEffect(runController, editor.id) {
        editor.id?.let { runController.refresh(it) }
    }
    val runId = runState.run?.takeIf { !it.phase.isTerminal() }?.id
    LaunchedEffect(runController, runId) {
        if (runId != null) runController.watch(runId)
    }
    val saved = savedDefinitionFor(definitions, editor)
    HorizontalDivider()
    Text(stringResource(R.string.workflow_run), style = MaterialTheme.typography.titleMedium)
    if (editor.id != null && saved == null && !saving) {
        Text(stringResource(R.string.workflow_run_save_first), Modifier.testTag("run-save-first"))
    }
    RunSectionBody(saved, runState, saving, onOpenApprovals, runController)
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun RunSectionBody(
    saved: WorkflowDefinition?,
    runState: WorkflowRunUiState,
    saving: Boolean,
    onOpenApprovals: () -> Unit,
    runController: WorkflowRunUiController,
) {
    val scope = rememberCoroutineScope()
    RunButton(
        enabled = canRunSaved(saved, saving, runState.busy, runState.run),
        onRun = {
            val target = saved ?: return@RunButton
            scope.launch { runController.start(target) }
        },
    )
    runState.errorCode?.let { code ->
        Text(workflowRunErrorMessage(code), Modifier.testTag("run-error"), color = MaterialTheme.colorScheme.error)
    }
    val run = runState.run
    if (run != null) {
        RunReceipt(run)
        if (!run.phase.isTerminal()) {
            RunControls(
                onCancel = { scope.launch { runController.cancel(run.id) } },
                onOpenApprovals = onOpenApprovals,
            )
        }
    }
    RunHistory(runState.history)
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun RunButton(enabled: Boolean, onRun: () -> Unit) {
    Button(onClick = onRun, enabled = enabled, modifier = Modifier.testTag("workflow-run")) {
        Text(stringResource(R.string.workflow_run))
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun RunControls(onCancel: () -> Unit, onOpenApprovals: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onCancel, modifier = Modifier.testTag("workflow-cancel")) {
            Text(stringResource(R.string.workflow_run_cancel))
        }
        TextButton(onClick = onOpenApprovals, modifier = Modifier.testTag("workflow-open-approvals")) {
            Text(stringResource(R.string.workflow_run_approvals))
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun RunHistory(history: List<WorkflowRunRecord>) {
    Text(stringResource(R.string.workflow_run_history), style = MaterialTheme.typography.titleSmall)
    if (history.isEmpty()) {
        Text(stringResource(R.string.workflow_run_no_history))
        return
    }
    history.take(MAX_HISTORY_ROWS).forEach { record ->
        Text(stringResource(R.string.workflow_run_id, record.id), Modifier.testTag("history-${record.id}"))
        Text(workflowPhaseLabel(record.phase), style = MaterialTheme.typography.bodySmall)
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun RunReceipt(record: WorkflowRunRecord) {
    Column(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.workflow_run_id, record.id), Modifier.testTag("run-id"))
        Text(stringResource(R.string.workflow_run_phase, workflowPhaseLabel(record.phase)), Modifier.testTag("run-phase"))
        record.nodeStates.forEach { (nodeId, state) ->
            Text(
                stringResource(R.string.workflow_run_node, nodeId, nodeStateLabel(state)),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("run-node-$nodeId"),
            )
        }
    }
}

internal fun nodeStateLabel(state: WorkflowNodeState): String = when (state) {
    WorkflowNodeState.Running -> "running"
    is WorkflowNodeState.Succeeded -> "done " + boundedValue(state.value)
    is WorkflowNodeState.Failed -> "failed: " + state.code
    WorkflowNodeState.Skipped -> "skipped"
}

internal fun boundedValue(value: JsonValue): String {
    val literal = value.literal()
    return if (literal.length <= MAX_VALUE_CHARS) literal else literal.take(MAX_VALUE_CHARS) + "…"
}

@Composable
private fun workflowRunErrorMessage(code: String): String = when (code) {
    "WORKFLOW_RUN_DISABLED" -> stringResource(R.string.workflow_run_error_disabled)
    "WORKFLOW_IO_FAILED" -> stringResource(R.string.workflow_run_error_io)
    else -> stringResource(R.string.workflow_editor_error_generic)
}

internal fun workflowPhaseLabel(phase: WorkflowRunPhase): String = when (phase) {
    WorkflowRunPhase.QUEUED -> "QUEUED"
    WorkflowRunPhase.RUNNING -> "RUNNING"
    WorkflowRunPhase.WAITING_APPROVAL -> "WAITING_APPROVAL"
    WorkflowRunPhase.SUCCESS -> "SUCCESS"
    WorkflowRunPhase.FAILED -> "FAILED"
    WorkflowRunPhase.CANCELLED -> "CANCELLED"
    WorkflowRunPhase.INTERRUPTED -> "INTERRUPTED"
}

private const val MAX_HISTORY_ROWS = 3
private const val MAX_VALUE_CHARS = 200
