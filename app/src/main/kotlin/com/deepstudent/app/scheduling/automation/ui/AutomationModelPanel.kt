package com.deepstudent.app.scheduling.automation.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.deepstudent.app.R
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ProviderProtocol
import kotlinx.coroutines.CoroutineScope

/** Local binding panel: no network discovery, no secret input, confirm is an explicit local action. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun AutomationModelPanel(controller: AutomationWorkspaceController, state: AutomationSiteState, scope: CoroutineScope) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.automation_model_title), style = MaterialTheme.typography.titleSmall)
        val bound = state.model
        if (bound == null) {
            Text(stringResource(R.string.automation_model_none), modifier = Modifier.testTag("automation-model-none"))
        } else {
            Text(
                "${bound.providerType} · ${bound.modelId} · window ${bound.window}",
                modifier = Modifier.testTag("automation-model-current"),
            )
        }
        var form by remember(bound) { mutableStateOf(bound?.let(AutomationModelForm::of) ?: AutomationModelForm()) }
        TextField(form.providerType, { form = form.copy(auth = form.auth.copy(providerType = it)) }, "provider") {
            stringResource(R.string.automation_model_provider)
        }
        TextField(form.endpoint, { form = form.copy(endpoint = it) }, "endpoint") { stringResource(R.string.automation_model_endpoint) }
        TextField(form.profileId, { form = form.copy(profileId = it) }, "profile") { stringResource(R.string.automation_model_profile) }
        TextField(form.modelId, { form = form.copy(modelId = it) }, "model") { stringResource(R.string.automation_model_model) }
        ChoiceChips(
            options = ProviderProtocol.entries.map { it to it.wireName },
            selected = form.protocol to form.protocol.wireName,
            tagPrefix = "automation-model-protocol-",
        ) { protocol -> form = form.copy(auth = form.auth.copy(protocol = protocol)) }
        // Only modes the device store can satisfy without an interactive OAuth prompt are offered.
        ChoiceChips(
            options = form.selectableAuthModes.map { it to it.wireName },
            selected = form.authMode to form.authMode.wireName,
            tagPrefix = "automation-model-auth-",
        ) { mode -> form = form.copy(auth = form.auth.copy(authMode = mode)) }
        TextField(form.credentialReference, { form = form.copy(auth = form.auth.copy(credentialReference = it)) }, "credential") {
            stringResource(R.string.automation_model_credential)
        }
        TextField(form.window, { form = form.copy(window = it) }, "window") { stringResource(R.string.automation_model_window) }
        TextField(form.inputLimit, {
            form = form.copy(inputLimit = it)
        }, "input-limit") { stringResource(R.string.automation_model_input_limit) }
        Text(stringResource(R.string.automation_model_warning))
        Button(
            enabled = !state.busy,
            onClick = { scope.dispatch { controller.confirmModel(form) } },
            modifier = Modifier.testTag("automation-model-confirm"),
        ) { Text(stringResource(R.string.automation_model_confirm)) }
        if (bound != null) {
            TextButton(
                enabled = !state.busy,
                onClick = { scope.dispatch { controller.clearModel() } },
                modifier = Modifier.testTag("automation-model-clear"),
            ) { Text(stringResource(R.string.automation_model_clear)) }
        }
    }
}

/** Wraps instead of clipping: long protocol/auth names stay reachable on a narrow panel. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun <T> ChoiceChips(
    options: List<Pair<T, String>>,
    selected: Pair<T, String>,
    tagPrefix: String,
    onSelect: (T) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 3) {
        options.forEach { option ->
            TextButton(
                onClick = { onSelect(option.first) },
                modifier = Modifier.testTag("$tagPrefix${option.second}"),
            ) { Text(if (selected.first == option.first) "[${option.second}]" else option.second) }
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun TextField(value: String, onValueChange: (String) -> Unit, tag: String, label: @Composable () -> String) {
    OutlinedTextField(
        value,
        onValueChange,
        Modifier.fillMaxWidth().testTag("automation-model-$tag"),
        label = { Text(label()) },
        singleLine = true,
    )
}
