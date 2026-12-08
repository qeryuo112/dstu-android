package com.deepstudent.features.workflow.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowOperations
import com.deepstudent.features.workflow.api.WorkflowPlanningOperations
import com.deepstudent.features.workflow.api.WorkflowStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
fun WorkflowWorkspacePanel(
    operations: WorkflowOperations,
    onOpenApprovals: () -> Unit,
    modifier: Modifier = Modifier,
    planning: WorkflowPlanningOperations? = null,
) {
    WorkflowEditorPanel(
        store = operations.definitions,
        availableTools = operations.tools(),
        modifier = modifier,
        operations = operations,
        onOpenApprovals = onOpenApprovals,
        planning = planning,
    )
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
fun WorkflowEditorPanel(
    store: WorkflowStore,
    availableTools: List<String>,
    modifier: Modifier = Modifier,
    operations: WorkflowOperations? = null,
    onOpenApprovals: () -> Unit = {},
    planning: WorkflowPlanningOperations? = null,
) {
    val controller = remember(store, availableTools) { WorkflowEditorController(store, availableTools) }
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(controller) { controller.refresh() }
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.workflow_editor_title), style = MaterialTheme.typography.titleLarge)
        state.errorCode?.let { code ->
            Text(workflowErrorMessage(code), Modifier.testTag("error"), color = MaterialTheme.colorScheme.error)
        }
        val editor = state.editor
        if (editor == null) {
            WorkflowListSection(state.definitions, scope, controller)
        } else {
            WorkflowEditorSection(
                editor = editor,
                state = state,
                availableTools = availableTools,
                runServices = WorkflowRunServices(operations, onOpenApprovals, planning),
                scope = scope,
                controller = controller,
            )
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun WorkflowListSection(
    definitions: List<WorkflowDefinition>,
    scope: CoroutineScope,
    controller: WorkflowEditorController,
) {
    Button(onClick = controller::newDraft, modifier = Modifier.testTag("new")) {
        Text(stringResource(R.string.workflow_editor_new))
    }
    if (definitions.isEmpty()) {
        Text(stringResource(R.string.workflow_editor_empty_list))
    } else {
        definitions.forEach { definition ->
            TextButton(
                onClick = { scope.launch { controller.open(definition.id) } },
                modifier = Modifier.testTag("open-${definition.id}"),
            ) {
                Text(definition.draft.name)
            }
        }
    }
}

internal data class WorkflowRunServices(
    val operations: WorkflowOperations?,
    val onOpenApprovals: () -> Unit,
    val planning: WorkflowPlanningOperations?,
)

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun WorkflowEditorSection(
    editor: WorkflowEditorDraft,
    state: WorkflowEditorViewState,
    availableTools: List<String>,
    runServices: WorkflowRunServices,
    scope: CoroutineScope,
    controller: WorkflowEditorController,
) {
    val saving = state.saving
    val nodeDialogOpen = state.nodeDialogOpen
    val editingNode = state.editingNode
    Text(
        text = editor.id?.let { stringResource(R.string.workflow_editor_editor_id, it) }
            ?: stringResource(R.string.workflow_editor_editor_new_id),
        modifier = Modifier.testTag("editor-id"),
        style = MaterialTheme.typography.labelMedium,
    )
    Text(stringResource(R.string.workflow_editor_revision, editor.revision))
    EditorFields(editor, saving, controller)
    HorizontalDivider()
    NodesSection(editor, saving, availableTools, nodeDialogOpen, editingNode, controller)
    HorizontalDivider()
    EdgesSection(editor, saving, controller)
    Button(
        onClick = { scope.launch { controller.save() } },
        enabled = !saving,
        modifier = Modifier.testTag("save"),
    ) {
        Text(stringResource(if (saving) R.string.workflow_editor_saving else R.string.workflow_editor_save))
    }
    TextButton(onClick = controller::closeEditor, enabled = !saving, modifier = Modifier.testTag("close-editor")) {
        Text(stringResource(R.string.workflow_editor_back))
    }
    WorkflowRunSection(state.definitions, editor, saving, runServices.operations, runServices.onOpenApprovals)
    WorkflowScheduleSection(
        definitionId = editor.id,
        scheduleTriggerIds = scheduleTriggerIdsOf(editor.graph.nodes),
        planning = runServices.planning,
    )
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun EditorFields(editor: WorkflowEditorDraft, saving: Boolean, controller: WorkflowEditorController) {
    OutlinedTextField(
        value = editor.name,
        onValueChange = controller::rename,
        enabled = !saving,
        label = { Text(stringResource(R.string.workflow_editor_name)) },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("name"),
    )
    OutlinedTextField(
        value = editor.description,
        onValueChange = controller::describe,
        enabled = !saving,
        label = { Text(stringResource(R.string.workflow_editor_note)) },
        modifier = Modifier
            .fillMaxWidth()
            .testTag("note"),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked = editor.enabled,
            onCheckedChange = controller::setEnabled,
            enabled = !saving,
            modifier = Modifier.testTag("workflow-enabled"),
        )
        Text(stringResource(R.string.workflow_editor_enabled))
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun NodesSection(
    editor: WorkflowEditorDraft,
    saving: Boolean,
    availableTools: List<String>,
    nodeDialogOpen: Boolean,
    editingNode: WorkflowNode?,
    controller: WorkflowEditorController,
) {
    Text(stringResource(R.string.workflow_editor_nodes), style = MaterialTheme.typography.titleMedium)
    if (editor.graph.nodes.isEmpty()) {
        Text(stringResource(R.string.workflow_editor_no_nodes))
    }
    val allIds = editor.graph.nodes.map { it.id }
    editor.graph.nodes.forEach { node ->
        NodeRow(
            node = node,
            enabled = !saving,
            onEdit = { controller.editingNode(node) },
            onRemove = { controller.removeNode(node.id) },
        )
    }
    TextButton(
        onClick = { controller.editingNode(null) },
        enabled = !saving,
        modifier = Modifier.testTag("add-node"),
    ) {
        Text(stringResource(R.string.workflow_editor_add_node))
    }
    if (nodeDialogOpen) {
        NodeEditorDialog(
            original = editingNode,
            allNodes = allIds,
            availableTools = availableTools,
            onDismiss = controller::cancelNodeEdit,
            onConfirm = { form -> controller.commitNode(editingNode?.id, form) },
        )
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun EdgesSection(editor: WorkflowEditorDraft, saving: Boolean, controller: WorkflowEditorController) {
    Text(stringResource(R.string.workflow_editor_edges), style = MaterialTheme.typography.titleMedium)
    if (editor.graph.edges.isEmpty()) {
        Text(stringResource(R.string.workflow_editor_no_edges))
    }
    editor.graph.edges.forEach { edge ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.workflow_editor_edge_with_rule, edge.from, edge.to, edgeRuleLabel(edge.rule)),
                Modifier.weight(1f),
            )
            TextButton(onClick = { controller.removeEdge(edge) }, enabled = !saving, modifier = Modifier.testTag("remove-edge")) {
                Text(stringResource(R.string.workflow_editor_remove_edge))
            }
        }
    }
    EdgeForm(editor.graph.nodes.map { it.id }, saving, controller)
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun NodeRow(node: WorkflowNode, enabled: Boolean, onEdit: () -> Unit, onRemove: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onEdit, enabled = enabled, modifier = Modifier.weight(1f).testTag("node-${node.id}")) {
            Column(Modifier.fillMaxWidth()) {
                Text(node.name)
                Text(nodeTypeLabel(node.action), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.workflow_editor_node_id, node.id), style = MaterialTheme.typography.labelSmall)
            }
        }
        TextButton(onClick = onRemove, enabled = enabled) { Text(stringResource(R.string.workflow_editor_remove_node)) }
    }
}

@Composable
private fun nodeTypeLabel(action: WorkflowAction): String = when (action) {
    is WorkflowAction.Trigger -> stringResource(
        if (action.kind.name == "SCHEDULE") {
            R.string.workflow_editor_node_type_trigger_schedule
        } else {
            R.string.workflow_editor_node_type_trigger
        },
    )

    is WorkflowAction.Tool -> stringResource(R.string.workflow_editor_node_type_tool)

    is WorkflowAction.Agent -> stringResource(R.string.workflow_editor_node_type_agent)

    is WorkflowAction.Condition -> stringResource(R.string.workflow_editor_node_type_condition)

    is WorkflowAction.Logic -> stringResource(R.string.workflow_editor_node_type_logic)

    is WorkflowAction.Extract -> stringResource(R.string.workflow_editor_node_type_extract)
}

@Composable
private fun edgeRuleLabel(rule: WorkflowEdgeRule): String = when (rule) {
    WorkflowEdgeRule.Default -> stringResource(R.string.workflow_editor_rule_default)

    WorkflowEdgeRule.OnSuccess -> stringResource(R.string.workflow_editor_rule_success)

    WorkflowEdgeRule.OnError -> stringResource(R.string.workflow_editor_rule_error)

    is WorkflowEdgeRule.BooleanResult -> stringResource(
        if (rule.expected) R.string.workflow_editor_rule_boolean_true else R.string.workflow_editor_rule_boolean_false,
    )

    is WorkflowEdgeRule.TextMatch -> stringResource(R.string.workflow_editor_rule_text_match_value, rule.pattern)
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun EdgeForm(nodes: List<String>, saving: Boolean, controller: WorkflowEditorController) {
    var from by remember(nodes) { mutableStateOf(nodes.firstOrNull().orEmpty()) }
    var to by remember(nodes) { mutableStateOf(nodes.drop(1).firstOrNull() ?: nodes.firstOrNull().orEmpty()) }
    var ruleType by remember { mutableStateOf("default") }
    var pattern by remember { mutableStateOf("") }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NodePicker(label = stringResource(R.string.workflow_editor_from), tag = "from", nodes = nodes, selected = from) { from = it }
        NodePicker(label = stringResource(R.string.workflow_editor_to), tag = "to", nodes = nodes, selected = to) { to = it }
    }
    RulePicker(ruleType, enabled = !saving) { ruleType = it }
    if (ruleType == "text_match") {
        OutlinedTextField(
            value = pattern,
            onValueChange = { pattern = it },
            label = { Text(stringResource(R.string.workflow_editor_pattern)) },
            modifier = Modifier.fillMaxWidth().testTag("edge-pattern"),
        )
    }
    Button(
        onClick = {
            controller.connect(from, to, edgeRule(ruleType, expected = true, pattern = pattern))
        },
        enabled = !saving && from.isNotEmpty() && to.isNotEmpty() && from != to,
        modifier = Modifier.testTag("add-edge"),
    ) {
        Text(stringResource(R.string.workflow_editor_add_edge))
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun RulePicker(selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.workflow_editor_rule))
            TextButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.testTag("edge-rule")) {
                Text(edgeRuleTypeLabel(selected))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                RULE_TYPES.forEach { type ->
                    DropdownMenuItem(text = { Text(edgeRuleTypeLabel(type)) }, onClick = {
                        expanded = false
                        onSelect(type)
                    })
                }
            }
        }
    }
}

@Composable
private fun edgeRuleTypeLabel(type: String): String = stringResource(
    when (type) {
        "on_success" -> R.string.workflow_editor_rule_success
        "on_error" -> R.string.workflow_editor_rule_error
        "boolean_true" -> R.string.workflow_editor_rule_boolean_true
        "boolean_false" -> R.string.workflow_editor_rule_boolean_false
        "text_match" -> R.string.workflow_editor_rule_text_match
        else -> R.string.workflow_editor_rule_default
    },
)

private val RULE_TYPES = listOf("default", "on_success", "on_error", "boolean_true", "boolean_false", "text_match")

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun NodePicker(label: String, tag: String, nodes: List<String>, selected: String, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = true }, modifier = Modifier.testTag(tag)) {
        Text("$label: $selected")
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
        nodes.forEachIndexed { index, node ->
            DropdownMenuItem(
                text = { Text(node) },
                modifier = Modifier.testTag("$tag-item-$index"),
                onClick = {
                    onSelect(node)
                    expanded = false
                },
            )
        }
    }
}

@Composable
private fun workflowErrorMessage(code: String): String = when (code) {
    "WORKFLOW_VERSION_CONFLICT" -> stringResource(R.string.workflow_editor_error_conflict)
    "WORKFLOW_INVALID" -> stringResource(R.string.workflow_editor_error_invalid)
    "WORKFLOW_NOT_FOUND" -> stringResource(R.string.workflow_editor_error_not_found)
    "WORKFLOW_IO_FAILED" -> stringResource(R.string.workflow_editor_error_io)
    else -> stringResource(R.string.workflow_editor_error_generic)
}
