package com.deepstudent.features.workflow.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
internal fun ValueField(
    label: String,
    tag: String,
    form: ValueForm,
    nodes: List<String>,
    onChange: (ValueForm) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        ValueModeRow(label, tag, form, onChange)
        when (form.mode) {
            ValueMode.LITERAL -> OutlinedTextField(
                value = form.text,
                onValueChange = { onChange(form.copy(text = it, changed = true)) },
                modifier = Modifier.fillMaxWidth().testTag(tag),
            )

            ValueMode.REF -> NodeRefPicker(tag, form, nodes, onChange)
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ValueModeRow(label: String, tag: String, form: ValueForm, onChange: (ValueForm) -> Unit) {
    var modeExpanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label)
        TextButton(onClick = { modeExpanded = true }, modifier = Modifier.testTag("$tag-mode")) {
            Text(
                stringResource(
                    if (form.mode ==
                        ValueMode.LITERAL
                    ) {
                        R.string.workflow_editor_value_literal
                    } else {
                        R.string.workflow_editor_value_ref
                    },
                ),
            )
        }
        DropdownMenu(expanded = modeExpanded, onDismissRequest = { modeExpanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.workflow_editor_value_literal)) },
                onClick = {
                    modeExpanded = false
                    onChange(form.copy(mode = ValueMode.LITERAL, changed = true))
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.workflow_editor_value_ref)) },
                onClick = {
                    modeExpanded = false
                    onChange(form.copy(mode = ValueMode.REF, changed = true))
                },
            )
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun NodeRefPicker(tag: String, form: ValueForm, nodes: List<String>, onChange: (ValueForm) -> Unit) {
    var nodeExpanded by remember { mutableStateOf(false) }
    TextButton(onClick = { nodeExpanded = true }, modifier = Modifier.testTag("$tag-node")) {
        Text(form.ref.ifEmpty { stringResource(R.string.workflow_editor_select_node) })
    }
    DropdownMenu(expanded = nodeExpanded, onDismissRequest = { nodeExpanded = false }) {
        nodes.forEach { nodeId ->
            DropdownMenuItem(text = { Text(nodeId) }, onClick = {
                nodeExpanded = false
                onChange(form.copy(ref = nodeId, changed = true))
            })
        }
    }
}
