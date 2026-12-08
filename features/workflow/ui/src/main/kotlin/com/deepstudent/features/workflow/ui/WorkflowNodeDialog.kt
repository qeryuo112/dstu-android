package com.deepstudent.features.workflow.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.deepstudent.features.workflow.api.WorkflowComparison
import com.deepstudent.features.workflow.api.WorkflowLogic
import com.deepstudent.features.workflow.api.WorkflowNode

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
internal fun NodeEditorDialog(
    original: WorkflowNode?,
    allNodes: List<String>,
    availableTools: List<String>,
    onDismiss: () -> Unit,
    onConfirm: (NodeForm) -> Unit,
) {
    val initial = remember(original, allNodes) {
        original?.let(NodeForm::from) ?: NodeForm.new(availableTools, allNodes)
    }
    var form by remember(initial) { mutableStateOf(initial) }
    val candidates = allNodes.filterNot { it == original?.id }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (original == null) R.string.workflow_editor_add_node else R.string.workflow_editor_edit_node))
        },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NodeIdentityFields(form, onChange = { form = it })
                NodeActionFields(form, candidates, availableTools, onChange = { form = it })
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(form) }, modifier = Modifier.testTag("node-confirm")) {
                Text(stringResource(R.string.workflow_editor_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("node-cancel")) {
                Text(stringResource(R.string.workflow_editor_cancel))
            }
        },
    )
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun NodeIdentityFields(form: NodeForm, onChange: (NodeForm) -> Unit) {
    var typeExpanded by remember { mutableStateOf(false) }
    Text(
        text = if (form.id.isEmpty()) {
            stringResource(R.string.workflow_editor_editor_new_id)
        } else {
            stringResource(R.string.workflow_editor_node_id, form.id)
        },
        modifier = Modifier.testTag("node-id"),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.workflow_editor_node_type))
        TextButton(onClick = { typeExpanded = true }, modifier = Modifier.testTag("node-type")) {
            Text(nodeKindLabel(form.kind))
        }
        DropdownMenu(expanded = typeExpanded, onDismissRequest = { typeExpanded = false }) {
            NodeKind.entries.forEach { kind ->
                DropdownMenuItem(
                    text = { Text(nodeKindLabel(kind)) },
                    modifier = Modifier.testTag("node-type-${kind.name.lowercase()}"),
                    onClick = {
                        typeExpanded = false
                        onChange(form.copy(kind = kind))
                    },
                )
            }
        }
    }
    OutlinedTextField(
        value = form.name,
        onValueChange = { onChange(form.copy(identity = form.identity.copy(name = it))) },
        label = { Text(stringResource(R.string.workflow_editor_node_name)) },
        modifier = Modifier.fillMaxWidth().testTag("node-name"),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = form.identity.x,
            onValueChange = { onChange(form.copy(identity = form.identity.copy(x = it))) },
            label = { Text(stringResource(R.string.workflow_editor_position_x)) },
            modifier = Modifier.weight(1f).testTag("node-x"),
        )
        OutlinedTextField(
            value = form.identity.y,
            onValueChange = { onChange(form.copy(identity = form.identity.copy(y = it))) },
            label = { Text(stringResource(R.string.workflow_editor_position_y)) },
            modifier = Modifier.weight(1f).testTag("node-y"),
        )
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
internal fun nodeKindLabel(kind: NodeKind): String = stringResource(
    when (kind) {
        NodeKind.TRIGGER_MANUAL -> R.string.workflow_editor_kind_trigger_manual
        NodeKind.TRIGGER_SCHEDULE -> R.string.workflow_editor_kind_trigger_schedule
        NodeKind.TOOL -> R.string.workflow_editor_kind_tool
        NodeKind.AGENT -> R.string.workflow_editor_kind_agent
        NodeKind.CONDITION -> R.string.workflow_editor_kind_condition
        NodeKind.LOGIC -> R.string.workflow_editor_kind_logic
        NodeKind.EXTRACT -> R.string.workflow_editor_kind_extract
    },
)

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun NodeActionFields(
    form: NodeForm,
    candidates: List<String>,
    availableTools: List<String>,
    onChange: (NodeForm) -> Unit,
) {
    when (form.kind) {
        NodeKind.TRIGGER_MANUAL, NodeKind.TRIGGER_SCHEDULE -> Text(nodeKindLabel(form.kind))

        NodeKind.TOOL -> ToolFields(form, availableTools, onChange)

        NodeKind.AGENT -> ValueField(
            stringResource(R.string.workflow_editor_prompt),
            "node-prompt",
            form.values.agentPrompt,
            candidates,
        ) { onChange(form.copy(values = form.values.copy(agentPrompt = it))) }

        NodeKind.CONDITION -> ConditionFields(form, candidates, onChange)

        NodeKind.LOGIC -> LogicFields(form, onChange)

        NodeKind.EXTRACT -> ExtractionFields(form, candidates, onChange)
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ToolFields(form: NodeForm, availableTools: List<String>, onChange: (NodeForm) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val shown = form.tool.toolName.ifEmpty { availableTools.firstOrNull().orEmpty() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.workflow_editor_kind_tool))
        TextButton(onClick = { expanded = true }, modifier = Modifier.testTag("node-tool")) {
            Text(shown.ifEmpty { stringResource(R.string.workflow_editor_select_tool) })
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            (availableTools + form.tool.toolName.takeIf { it.isNotEmpty() && it !in availableTools }.orEmpty()).forEach { tool ->
                DropdownMenuItem(
                    text = { Text(toolLabel(tool, availableTools)) },
                    modifier = Modifier.testTag("node-tool-$tool"),
                    onClick = {
                        expanded = false
                        onChange(form.copy(tool = form.tool.copy(toolName = tool)))
                    },
                )
            }
        }
    }
    form.tool.arguments.forEachIndexed { index, (key, value) ->
        ArgumentRow(form, index, key, value, onChange)
    }
    TextButton(
        onClick = {
            onChange(
                form.copy(
                    tool = form.tool.copy(
                        arguments =
                        form.tool.arguments + ("arg${form.tool.arguments.size}" to ValueForm.of(null)),
                    ),
                ),
            )
        },
        modifier = Modifier.testTag("node-add-arg"),
    ) {
        Text(stringResource(R.string.workflow_editor_add_argument))
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ArgumentRow(
    form: NodeForm,
    index: Int,
    key: String,
    value: ValueForm,
    onChange: (NodeForm) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = key,
            onValueChange = { newKey ->
                val updated = form.tool.arguments.toMutableList().also { it[index] = newKey to value }
                onChange(form.copy(tool = form.tool.copy(arguments = updated)))
            },
            label = { Text(stringResource(R.string.workflow_editor_argument_key)) },
            modifier = Modifier.weight(1f).testTag("node-arg-key-$index"),
        )
        TextButton(onClick = {
            onChange(form.copy(tool = form.tool.copy(arguments = form.tool.arguments.filterIndexed { position, _ -> position != index })))
        }) { Text(stringResource(R.string.workflow_editor_remove_argument)) }
    }
    ValueField(stringResource(R.string.workflow_editor_value), "node-arg-$index", value, emptyList()) { changed ->
        val updated = form.tool.arguments.toMutableList().also { it[index] = key to changed }
        onChange(form.copy(tool = form.tool.copy(arguments = updated)))
    }
}

@Composable
private fun toolLabel(tool: String, availableTools: List<String>): String =
    if (tool in availableTools) tool else "$tool (${stringResource(R.string.workflow_editor_tool_unavailable)})"

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ConditionFields(form: NodeForm, candidates: List<String>, onChange: (NodeForm) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ValueField(stringResource(R.string.workflow_editor_left), "node-left", form.values.conditionLeft, candidates) {
        onChange(form.copy(values = form.values.copy(conditionLeft = it)))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { expanded = true }, modifier = Modifier.testTag("node-operator")) {
            Text(form.values.comparison.name)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            WorkflowComparison.entries.forEach { operator ->
                DropdownMenuItem(text = { Text(operator.name) }, onClick = {
                    expanded = false
                    onChange(form.copy(values = form.values.copy(comparison = operator)))
                })
            }
        }
    }
    ValueField(stringResource(R.string.workflow_editor_right), "node-right", form.values.conditionRight, candidates) {
        onChange(form.copy(values = form.values.copy(conditionRight = it)))
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun LogicFields(form: NodeForm, onChange: (NodeForm) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        WorkflowLogic.entries.forEach { logic ->
            TextButton(onClick = {
                onChange(form.copy(values = form.values.copy(logic = logic)))
            }, modifier = Modifier.testTag("logic-${logic.name}")) {
                Text(if (form.values.logic == logic) "[${logic.name}]" else logic.name)
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ExtractionFields(form: NodeForm, candidates: List<String>, onChange: (NodeForm) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.workflow_editor_extraction))
        TextButton(onClick = { expanded = true }, modifier = Modifier.testTag("extract-kind")) {
            Text(extractionKindLabel(extractionKindOf(form.extraction)))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ExtractionKind.entries.forEach { kind ->
                DropdownMenuItem(text = { Text(extractionKindLabel(kind)) }, onClick = {
                    expanded = false
                    val source = form.extraction.source ?: ValueForm.of(
                        candidates.firstOrNull()?.let {
                            com.deepstudent.features.workflow.api.WorkflowValue.NodeOutput(it)
                        },
                    )
                    onChange(form.copy(extraction = defaultExtractionForm(kind, source)))
                })
            }
        }
    }
    ExtractionBody(form.extraction, candidates) { onChange(form.copy(extraction = it)) }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ExtractionBody(
    extraction: ExtractionForm,
    candidates: List<String>,
    onChange: (ExtractionForm) -> Unit,
) {
    when (extraction) {
        is ExtractionForm.Regex -> RegexFields(extraction, candidates, onChange)
        is ExtractionForm.Json -> JsonFields(extraction, candidates, onChange)
        is ExtractionForm.Substring -> SubstringFields(extraction, candidates, onChange)
        is ExtractionForm.Concat -> ConcatFields(extraction, candidates, onChange)
        is ExtractionForm.RandomInt -> RandomIntFields(extraction, onChange)
        is ExtractionForm.RandomString -> RandomStringFields(extraction, onChange)
    }
}

@Composable
private fun extractionKindLabel(kind: ExtractionKind): String = when (kind) {
    ExtractionKind.REGEX -> stringResource(R.string.workflow_editor_extract_regex)
    ExtractionKind.JSON -> stringResource(R.string.workflow_editor_extract_json)
    ExtractionKind.SUBSTRING -> stringResource(R.string.workflow_editor_extract_substring)
    ExtractionKind.CONCAT -> stringResource(R.string.workflow_editor_extract_concat)
    ExtractionKind.RANDOM_INT -> stringResource(R.string.workflow_editor_extract_random_int)
    ExtractionKind.RANDOM_STRING -> stringResource(R.string.workflow_editor_extract_random_string)
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun RegexFields(form: ExtractionForm.Regex, candidates: List<String>, onChange: (ExtractionForm) -> Unit) {
    ValueField(stringResource(R.string.workflow_editor_source), "extract-source", form.source, candidates) {
        onChange(form.copy(source = it))
    }
    OutlinedTextField(
        value = form.pattern,
        onValueChange = { onChange(form.copy(pattern = it)) },
        label = { Text(stringResource(R.string.workflow_editor_pattern)) },
        modifier = Modifier.fillMaxWidth().testTag("extract-pattern"),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = form.group,
            onValueChange = { onChange(form.copy(group = it)) },
            label = { Text(stringResource(R.string.workflow_editor_group)) },
            modifier = Modifier.weight(1f).testTag("extract-group"),
        )
        OutlinedTextField(
            value = form.defaultValue,
            onValueChange = { onChange(form.copy(defaultValue = it)) },
            label = { Text(stringResource(R.string.workflow_editor_default)) },
            modifier = Modifier.weight(2f).testTag("extract-default"),
        )
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun JsonFields(form: ExtractionForm.Json, candidates: List<String>, onChange: (ExtractionForm) -> Unit) {
    ValueField(stringResource(R.string.workflow_editor_source), "extract-source", form.source, candidates) {
        onChange(form.copy(source = it))
    }
    OutlinedTextField(
        value = form.path,
        onValueChange = { onChange(form.copy(path = it)) },
        label = { Text(stringResource(R.string.workflow_editor_path)) },
        modifier = Modifier.fillMaxWidth().testTag("extract-path"),
    )
    OutlinedTextField(
        value = form.defaultValue,
        onValueChange = { onChange(form.copy(defaultValue = it)) },
        label = { Text(stringResource(R.string.workflow_editor_default)) },
        modifier = Modifier.fillMaxWidth().testTag("extract-default"),
    )
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun SubstringFields(form: ExtractionForm.Substring, candidates: List<String>, onChange: (ExtractionForm) -> Unit) {
    ValueField(stringResource(R.string.workflow_editor_source), "extract-source", form.source, candidates) {
        onChange(form.copy(source = it))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = form.start,
            onValueChange = { onChange(form.copy(start = it)) },
            label = { Text(stringResource(R.string.workflow_editor_start)) },
            modifier = Modifier.weight(1f).testTag("extract-start"),
        )
        OutlinedTextField(
            value = form.length,
            onValueChange = { onChange(form.copy(length = it)) },
            label = { Text(stringResource(R.string.workflow_editor_length)) },
            modifier = Modifier.weight(1f).testTag("extract-length"),
        )
    }
    OutlinedTextField(
        value = form.defaultValue,
        onValueChange = { onChange(form.copy(defaultValue = it)) },
        label = { Text(stringResource(R.string.workflow_editor_default)) },
        modifier = Modifier.fillMaxWidth().testTag("extract-default"),
    )
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ConcatFields(form: ExtractionForm.Concat, candidates: List<String>, onChange: (ExtractionForm) -> Unit) {
    form.values.forEachIndexed { index, value ->
        ValueField(stringResource(R.string.workflow_editor_value), "concat-$index", value, candidates) {
            val updated = form.values.toMutableList().also { list -> list[index] = it }
            onChange(form.copy(values = updated))
        }
    }
    TextButton(
        onClick = { onChange(form.copy(values = form.values + ValueForm.of(null))) },
        modifier = Modifier.testTag("concat-add"),
    ) {
        Text(stringResource(R.string.workflow_editor_add_value))
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun RandomIntFields(form: ExtractionForm.RandomInt, onChange: (ExtractionForm) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = form.min,
            onValueChange = { onChange(form.copy(min = it)) },
            label = { Text(stringResource(R.string.workflow_editor_min)) },
            modifier = Modifier.weight(1f).testTag("extract-min"),
        )
        OutlinedTextField(
            value = form.max,
            onValueChange = { onChange(form.copy(max = it)) },
            label = { Text(stringResource(R.string.workflow_editor_max)) },
            modifier = Modifier.weight(1f).testTag("extract-max"),
        )
        OutlinedTextField(
            value = form.fixed,
            onValueChange = { onChange(form.copy(fixed = it)) },
            label = { Text(stringResource(R.string.workflow_editor_fixed)) },
            modifier = Modifier.weight(1f).testTag("extract-fixed"),
        )
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun RandomStringFields(form: ExtractionForm.RandomString, onChange: (ExtractionForm) -> Unit) {
    OutlinedTextField(
        value = form.length,
        onValueChange = { onChange(form.copy(length = it)) },
        label = { Text(stringResource(R.string.workflow_editor_length)) },
        modifier = Modifier.fillMaxWidth().testTag("extract-length"),
    )
    OutlinedTextField(
        value = form.charset,
        onValueChange = { onChange(form.copy(charset = it)) },
        label = { Text(stringResource(R.string.workflow_editor_charset)) },
        modifier = Modifier.fillMaxWidth().testTag("extract-charset"),
    )
    OutlinedTextField(
        value = form.fixed,
        onValueChange = { onChange(form.copy(fixed = it)) },
        label = { Text(stringResource(R.string.workflow_editor_fixed)) },
        modifier = Modifier.fillMaxWidth().testTag("extract-fixed"),
    )
}
