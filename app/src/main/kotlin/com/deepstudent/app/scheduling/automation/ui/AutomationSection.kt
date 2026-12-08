package com.deepstudent.app.scheduling.automation.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.deepstudent.app.R
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.ui.ScheduleShapeFields
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private const val RUN_POLL_MILLIS = 2_000L

/** Section inside the existing "schedules" panel; the legacy note/reminder form above stays untouched. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun AutomationSection(port: AutomationWorkspacePort) {
    val controller = remember(port) { AutomationWorkspaceController(port) }
    val scope = rememberCoroutineScope()
    val updates = remember(controller) { mutableStateOf(controller.state) }
    DisposableEffect(controller) {
        controller.updates = updates
        onDispose { controller.detach() }
    }
    val state = updates.value
    LaunchedEffect(controller) {
        controller.load()
    }
    // Any open history keeps observing; one sequential pass per tick so slow reads never stack up.
    val observing = state.historyOpenFor.sorted()
    LaunchedEffect(observing) {
        while (observing.isNotEmpty()) {
            delay(RUN_POLL_MILLIS)
            controller.pollSequentially(observing)
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Text(stringResource(R.string.automation_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.automation_explanation))
        NotificationPermissionNotice()
        state.message?.let { Message(it, controller) }
        Button(onClick = { controller.startCreate() }, modifier = Modifier.testTag("automation-new")) {
            Text(stringResource(R.string.automation_new))
        }
        state.editing?.let { editing ->
            AutomationFormView(
                editing = editing,
                isNew = state.definitions.none { it.id == editing.id },
                busy = state.busy,
                onChange = controller::changeForm,
                onSave = { scope.dispatch(controller::save) },
                onCancel = controller::cancelEditing,
            )
        }
        if (state.definitions.isEmpty()) Text(stringResource(R.string.automation_empty), modifier = Modifier.testTag("automation-empty"))
        state.definitions.forEach { definition -> AutomationRow(definition, controller, state, scope) }
        AutomationModelPanel(controller, state, scope)
    }
}

/**
 * OS notification permission is separate from the local agent allowance: the user may grant it here,
 * and saving plus the in-app to-do/failure state keep working when it is denied.
 */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun NotificationPermissionNotice() {
    val context = LocalContext.current
    val missing = remember(context) {
        Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    }
    if (!missing) return
    var asked by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { asked = true }
    Text(stringResource(R.string.automation_notice_permission), modifier = Modifier.testTag("automation-notice-permission"))
    if (!asked) {
        TextButton(
            onClick = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) },
            modifier = Modifier.testTag("automation-notify-permission"),
        ) { Text(stringResource(R.string.automation_notify_permission_action)) }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun Message(message: AutomationMessage, controller: AutomationWorkspaceController) {
    TextButton(onClick = controller::dismissMessage, modifier = Modifier.testTag("automation-message-${message.name.lowercase()}")) {
        Text(stringResource(message.textRes()))
    }
}

private fun AutomationMessage.textRes(): Int = MESSAGE_TEXT[this] ?: R.string.automation_error_save

/** One table instead of a long conditional chain; every message resolves through it. */
private val MESSAGE_TEXT: Map<AutomationMessage, Int> = mapOf(
    AutomationMessage.LOAD_FAILED to R.string.automation_error_load,
    AutomationMessage.SAVE_FAILED to R.string.automation_error_save,
    AutomationMessage.VERSION_CONFLICT to R.string.automation_error_conflict,
    AutomationMessage.INVALID_FORM to R.string.automation_error_invalid,
    AutomationMessage.ENABLE_FAILED to R.string.automation_error_toggle,
    AutomationMessage.DISABLE_FAILED to R.string.automation_error_toggle,
    AutomationMessage.DELETE_FAILED to R.string.automation_error_delete,
    AutomationMessage.RUN_FAILED to R.string.automation_error_run,
    AutomationMessage.CANCEL_FAILED to R.string.automation_error_cancel,
    AutomationMessage.AUTHORIZE_FAILED to R.string.automation_error_authorize,
    AutomationMessage.MODEL_FAILED to R.string.automation_error_model,
    AutomationMessage.RUNS_FAILED to R.string.automation_error_runs,
    AutomationMessage.MODEL_SAVED to R.string.automation_model_saved,
    AutomationMessage.MODEL_CLEARED to R.string.automation_model_cleared,
    AutomationMessage.CONFIRM_PENDING to R.string.automation_run_blocked,
    AutomationMessage.BUSY to R.string.automation_error_busy,
)

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun AutomationRow(
    definition: AutomationDefinition,
    controller: AutomationWorkspaceController,
    state: AutomationSiteState,
    scope: CoroutineScope,
) {
    var confirming by remember(definition.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        RowTitle(definition)
        Text(
            enabledLabel(definition) + " · " + nextRun(definition) + " · " + authorizationLabel(definition, state),
            modifier = Modifier.testTag("automation-state-${definition.draft.name}"),
        )
        RowActions(definition, state, controller, scope) { confirming = true }
        if (confirming) DeleteConfirm(definition, controller, scope) { confirming = false }
        state.pendingAuthorization(definition)?.let { text -> Approval(definition, text, state, controller, scope) }
        if (state.historyOpenFor.contains(definition.id)) {
            HistoryView(state.history[definition.id].orEmpty(), controller, scope, definition.draft.name)
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun RowTitle(definition: AutomationDefinition) {
    Text(
        "${definition.draft.name} · ${actionLabel(definition.draft.action)} · " +
            "${definition.draft.schedule.kind.name} · v${definition.version}",
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.testTag("automation-row-${definition.draft.name}"),
    )
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun RowActions(
    definition: AutomationDefinition,
    state: AutomationSiteState,
    controller: AutomationWorkspaceController,
    scope: CoroutineScope,
    onDelete: () -> Unit,
) {
    val name = definition.draft.name
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 3) {
        TextButton(
            onClick = { scope.dispatch { controller.setEnabled(definition, !definition.draft.enabled) } },
            modifier = Modifier.testTag(if (definition.draft.enabled) "automation-disable-$name" else "automation-enable-$name"),
        ) { Text(stringResource(if (definition.draft.enabled) R.string.automation_disable else R.string.automation_enable)) }
        TextButton(
            onClick = { scope.dispatch { controller.runNow(definition) } },
            modifier = Modifier.testTag("automation-run-$name"),
        ) { Text(stringResource(R.string.automation_run_now)) }
        TextButton(
            onClick = { scope.dispatch { controller.openEditor(definition) } },
            modifier = Modifier.testTag("automation-edit-$name"),
        ) { Text(stringResource(R.string.automation_edit)) }
        TextButton(
            onClick = {
                if (state.historyOpenFor.contains(definition.id)) {
                    controller.closeHistory(definition.id)
                } else {
                    scope.dispatch { controller.refreshRuns(definition.id) }
                }
            },
            modifier = Modifier.testTag("automation-history-$name"),
        ) { Text(stringResource(R.string.automation_history)) }
        TextButton(onClick = onDelete, modifier = Modifier.testTag("automation-delete-$name")) {
            Text(stringResource(R.string.automation_delete))
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun DeleteConfirm(
    definition: AutomationDefinition,
    controller: AutomationWorkspaceController,
    scope: CoroutineScope,
    onDismiss: () -> Unit,
) {
    val name = definition.draft.name
    Text(stringResource(R.string.automation_delete_confirm))
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(
            onClick = {
                onDismiss()
                scope.dispatch { controller.delete(definition) }
            },
            modifier = Modifier.testTag("automation-delete-confirm-$name"),
        ) { Text(stringResource(R.string.automation_delete)) }
        TextButton(onClick = onDismiss, modifier = Modifier.testTag("automation-delete-keep-$name")) {
            Text(stringResource(R.string.automation_keep))
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun Approval(
    definition: AutomationDefinition,
    text: String,
    state: AutomationSiteState,
    controller: AutomationWorkspaceController,
    scope: CoroutineScope,
) {
    val name = definition.draft.name
    Text(text, modifier = Modifier.testTag("automation-approval-$name"))
    Button(
        enabled = !state.busy,
        onClick = { scope.dispatch { controller.authorize(definition) } },
        modifier = Modifier.testTag("automation-approve-$name"),
    ) { Text(stringResource(R.string.automation_approve)) }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun HistoryView(runs: List<AutomationRun>, controller: AutomationWorkspaceController, scope: CoroutineScope, name: String) {
    if (runs.isEmpty()) {
        Text("—", modifier = Modifier.testTag("automation-runs-empty-$name"))
        return
    }
    latestRuns(runs).forEach { run ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "${run.times.scheduledFor.atZone(
                    ZoneId.systemDefault(),
                ).format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))} · ${run.status.name}",
                modifier = Modifier.testTag("automation-run-status-${run.id}"),
            )
            if (run.status.inFlight) {
                TextButton(
                    onClick = { scope.dispatch { controller.cancelRun(run) } },
                    modifier = Modifier.testTag("automation-cancel-run-${run.id}"),
                ) { Text(stringResource(R.string.automation_cancel_run)) }
            }
        }
    }
}

@Composable
private fun actionLabel(action: AutomationAction): String =
    stringResource(if (action == AutomationAction.AGENT_TURN) R.string.automation_action_agent else R.string.automation_action_notify)

@Composable
private fun enabledLabel(definition: AutomationDefinition): String =
    stringResource(if (definition.draft.enabled) R.string.automation_state_enabled else R.string.automation_state_disabled)

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun AutomationFormView(
    editing: AutomationEditing,
    isNew: Boolean,
    busy: Boolean,
    onChange: (AutomationForm) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    val form = editing.form
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(if (isNew) R.string.automation_new else R.string.automation_edit), style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            form.name,
            { onChange(form.copy(name = it)) },
            Modifier.fillMaxWidth().testTag("automation-field-name"),
            label = { Text(stringResource(R.string.automation_name)) },
            singleLine = true,
        )
        OutlinedTextField(
            form.prompt,
            { onChange(form.copy(prompt = it)) },
            Modifier.fillMaxWidth().testTag("automation-field-prompt"),
            label = { Text(stringResource(R.string.automation_prompt)) },
        )
        if (form.actionSwitchAllowed) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 3) {
                AutomationAction.entries.forEach { action ->
                    TextButton(
                        onClick = { onChange(form.copy(action = action)) },
                        modifier = Modifier.testTag("automation-action-${action.name.lowercase()}"),
                    ) { Text(if (form.action == action) "[${actionLabel(action)}]" else actionLabel(action)) }
                }
            }
        } else {
            Text(stringResource(R.string.automation_action_locked), modifier = Modifier.testTag("automation-action-locked"))
        }
        // Enabling an existing definition is its own versioned action on the row, never a save field.
        if (isNew) {
            NewEnabledChoice(form, onChange)
        } else {
            Text(stringResource(R.string.automation_toggle_on_row), modifier = Modifier.testTag("automation-enabled-on-row"))
        }
        ScheduleFields(form.schedule) { onChange(form.copy(schedule = it)) }
        CatchUpFields(form, onChange)
        if (form.action == AutomationAction.AGENT_TURN) AgentFields(form, onChange)
        OptionsFields(form, onChange)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(enabled = !busy, onClick = onSave, modifier = Modifier.testTag("automation-save")) {
                Text(stringResource(R.string.automation_save))
            }
            TextButton(onClick = onCancel, modifier = Modifier.testTag("automation-cancel")) {
                Text(stringResource(R.string.automation_cancel))
            }
        }
    }
}

/** Only a brand-new definition picks its first enabled state here; agent turns start disabled. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun NewEnabledChoice(form: AutomationForm, onChange: (AutomationForm) -> Unit) {
    if (form.action == AutomationAction.AGENT_TURN) {
        Text(stringResource(R.string.automation_agent_starts_disabled), modifier = Modifier.testTag("automation-agent-starts-disabled"))
        return
    }
    Row {
        Checkbox(
            checked = form.enabled,
            onCheckedChange = { onChange(form.copy(enabled = it)) },
            modifier = Modifier.testTag("automation-enabled"),
        )
        Text(stringResource(R.string.automation_enabled))
    }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun ScheduleFields(fields: ScheduleShapeFields, onChange: (ScheduleShapeFields) -> Unit) {
    Text(stringResource(R.string.automation_kind))
    KindChips(fields, onChange)
    if (fields.kind != AutomationScheduleKind.INTERVAL) {
        Field(fields.time, { onChange(fields.copy(time = it)) }, "time") { stringResource(R.string.automation_time) }
        Field(fields.timezone, { onChange(fields.copy(timezone = it)) }, "timezone") { stringResource(R.string.automation_timezone) }
    } else {
        Field(fields.intervalMinutes, { onChange(fields.copy(intervalMinutes = it)) }, "interval") {
            stringResource(R.string.automation_interval)
        }
    }
    KindFields(fields, onChange)
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun KindChips(fields: ScheduleShapeFields, onChange: (ScheduleShapeFields) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 3) {
        AutomationScheduleKind.entries.forEach { kind ->
            TextButton(
                onClick = { onChange(fields.copy(kind = kind)) },
                modifier = Modifier.testTag("automation-schedule-kind-${kind.name.lowercase()}"),
            ) { Text(if (fields.kind == kind) "[${kind.name}]" else kind.name) }
        }
    }
}

/** One extra field per kind that needs it; daily, weekdays and interval need nothing beyond the shared row. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun KindFields(fields: ScheduleShapeFields, onChange: (ScheduleShapeFields) -> Unit) {
    when (fields.kind) {
        AutomationScheduleKind.WEEKLY -> WeeklyFields(fields, onChange)

        AutomationScheduleKind.MONTHLY -> Field(fields.dayOfMonth, { onChange(fields.copy(dayOfMonth = it)) }, "day-of-month") {
            stringResource(R.string.automation_day_of_month)
        }

        AutomationScheduleKind.ONCE -> Field(fields.date, { onChange(fields.copy(date = it)) }, "date") {
            stringResource(R.string.automation_date)
        }

        else -> Unit
    }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun WeeklyFields(fields: ScheduleShapeFields, onChange: (ScheduleShapeFields) -> Unit) {
    Field(fields.weekday, { onChange(fields.copy(weekday = it)) }, "weekday") { stringResource(R.string.automation_weekday) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 4) {
        (0..6).forEach { day ->
            TextButton(
                onClick = { onChange(fields.copy(weekdays = toggleDay(fields.weekdays, day))) },
                modifier = Modifier.testTag("automation-weekday-$day"),
            ) { Text(if (fields.weekdays.split(',').any { it.trim() == day.toString() }) "[$day]" else day.toString()) }
        }
    }
    Field(fields.weekdays, { onChange(fields.copy(weekdays = it)) }, "weekdays") { stringResource(R.string.automation_weekdays) }
}

/** Adds or removes one day without dropping the other selected days. */
internal fun toggleDay(raw: String, day: Int): String {
    val days = raw.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it in 0..6 }
    return (if (day in days) days - day else days + day).distinct().sorted().joinToString(",")
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun AgentFields(form: AutomationForm, onChange: (AutomationForm) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        AutomationSessionMode.entries.forEach { mode ->
            TextButton(
                onClick = { onChange(form.copy(agent = form.agent.copy(sessionMode = mode))) },
                modifier = Modifier.testTag("automation-session-${mode.name.lowercase()}"),
            ) { Text(if (form.agent.sessionMode == mode) "[${mode.name}]" else mode.name) }
        }
    }
    Field(form.agent.modelId, { onChange(form.copy(agent = form.agent.copy(modelId = it))) }, "model-id") {
        stringResource(R.string.automation_model_id)
    }
}

/** The contract's three late policies, always visible; they stay independent of the advanced numeric fold. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun CatchUpFields(form: AutomationForm, onChange: (AutomationForm) -> Unit) {
    Text(stringResource(R.string.automation_catchup), modifier = Modifier.testTag("automation-catchup-label"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), maxItemsInEachRow = 3) {
        AutomationCatchUp.entries.forEach { catchUp ->
            TextButton(
                onClick = { onChange(form.copy(options = form.options.copy(catchUp = catchUp))) },
                modifier = Modifier.testTag("automation-catchup-${catchUp.name.lowercase()}"),
            ) { Text(if (form.options.catchUp == catchUp) "[${catchUp.label()}]" else catchUp.label()) }
        }
    }
}

@Composable
private fun AutomationCatchUp.label(): String = stringResource(CATCH_UP_TEXT.getValue(this))

private val CATCH_UP_TEXT = mapOf(
    AutomationCatchUp.SKIP to R.string.automation_catchup_skip,
    AutomationCatchUp.RUN_ONCE to R.string.automation_catchup_run_once,
    AutomationCatchUp.CATCH_UP_ALL to R.string.automation_catchup_all,
)

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun OptionsFields(form: AutomationForm, onChange: (AutomationForm) -> Unit) {
    TextButton(
        onClick = { onChange(form.copy(showOptions = !form.showOptions)) },
        modifier = Modifier.testTag("automation-options-toggle"),
    ) {
        Text((if (form.showOptions) "▾ " else "▸ ") + stringResource(R.string.automation_options))
    }
    if (!form.showOptions) return
    val options = form.options
    Field(options.timeoutSeconds, { onChange(form.copy(options = options.copy(timeoutSeconds = it))) }, "timeout") {
        stringResource(R.string.automation_timeout)
    }
    Field(options.maxRetries, { onChange(form.copy(options = options.copy(maxRetries = it))) }, "retries") {
        stringResource(R.string.automation_retries)
    }
    Field(options.retryBackoffSeconds, { onChange(form.copy(options = options.copy(retryBackoffSeconds = it))) }, "backoff") {
        stringResource(R.string.automation_backoff)
    }
}

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
private fun Field(value: String, onValueChange: (String) -> Unit, tag: String, label: @Composable () -> String) {
    OutlinedTextField(
        value,
        onValueChange,
        Modifier.fillMaxWidth().testTag("automation-field-$tag"),
        label = { Text(label()) },
        singleLine = true,
    )
}

/** The port already returns newest-first, so the visible slice is the newest ten with no second reversal. */
internal fun latestRuns(runs: List<AutomationRun>): List<AutomationRun> = runs.take(10)

internal val AutomationRunStatus.inFlight: Boolean
    get() = this == AutomationRunStatus.QUEUED || this == AutomationRunStatus.RUNNING || this == AutomationRunStatus.RETRYING

internal fun nextRun(definition: AutomationDefinition): String = definition.timing.nextRunAt
    ?.let { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault()).format(it) } ?: "—"

internal fun authorizationLabel(definition: AutomationDefinition, state: AutomationSiteState): String = when {
    definition.draft.action == AutomationAction.NOTIFY -> "notify"
    state.authorization[definition.id] == AutomationAuthorization.ALLOWED -> "v${definition.version}:allowed"
    else -> "v${definition.version}:unauthorized"
}

internal fun CoroutineScope.dispatch(action: suspend () -> Unit) {
    launch {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
    }
}
