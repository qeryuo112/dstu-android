package com.deepstudent.features.workflow.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowPlan
import com.deepstudent.features.workflow.api.WorkflowPlanDraft
import com.deepstudent.features.workflow.api.WorkflowPlanningOperations
import com.deepstudent.features.workflow.api.WorkflowTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant

internal data class PlanFields(
    val kind: AutomationScheduleKind = AutomationScheduleKind.DAILY,
    val time: String = "09:00",
    val weekday: String = "1",
    val dayOfMonth: String = "1",
    val intervalMinutes: String = "30",
    val date: String = "",
    val timezone: String = "",
)

internal data class PlanForm(
    val fields: PlanFields = PlanFields(),
    val catchUp: AutomationCatchUp = AutomationCatchUp.RUN_ONCE,
    val enabled: Boolean = true,
)

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun WorkflowScheduleSection(
    definitionId: String?,
    scheduleTriggerIds: List<String>,
    planning: WorkflowPlanningOperations?,
) {
    if (planning == null || definitionId == null || scheduleTriggerIds.isEmpty()) return
    var plans by remember(definitionId, planning) { mutableStateOf<List<WorkflowPlan>>(emptyList()) }
    var form by remember(definitionId) { mutableStateOf(PlanForm()) }
    var error by remember(definitionId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    suspend fun reload() {
        plans = planning.list().filter { it.draft.workflowId == definitionId }
    }
    LaunchedEffect(definitionId, planning) { attempt("load_failed") { reload() } }
    HorizontalDivider()
    Text("定时", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("workflow-schedule-title"))
    ScheduleBody(
        plans = plans,
        planning = planning,
        target = ScheduleTarget(definitionId, scheduleTriggerIds),
        form = form,
        scope = scope,
        callbacks = ScheduleCallbacks(
            reload = { reload() },
            onForm = { form = it },
            onError = { error = it },
        ),
    )
    error?.let { Text(it, modifier = Modifier.testTag("schedule-error"), color = MaterialTheme.colorScheme.error) }
}

internal data class ScheduleTarget(val definitionId: String, val triggerIds: List<String>)

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ScheduleBody(
    plans: List<WorkflowPlan>,
    planning: WorkflowPlanningOperations,
    target: ScheduleTarget,
    form: PlanForm,
    scope: kotlinx.coroutines.CoroutineScope,
    callbacks: ScheduleCallbacks,
) {
    if (plans.isEmpty()) Text("尚未设置定时", modifier = Modifier.testTag("workflow-schedule-empty"))
    plans.forEach { plan ->
        PlanRowView(
            plan = plan,
            onToggle = { scope.launch { toggle(planning, plan, callbacks.reload) { callbacks.onError(it) } } },
            onDelete = { scope.launch { remove(planning, plan, callbacks.reload) { callbacks.onError(it) } } },
        )
    }
    val available = unoccupiedTriggerIds(target.triggerIds, plans)
    if (available.isNotEmpty()) {
        ScheduleFormFields(form, callbacks.onForm)
        Button(
            onClick = {
                scope.launch {
                    val failure = createPlan(planning, target.definitionId, available.first(), form)
                    if (failure != null) callbacks.onError(failure)
                    callbacks.reload()
                }
            },
            modifier = Modifier.testTag("schedule-create"),
        ) { Text("创建定时") }
    }
}

internal class ScheduleCallbacks(val reload: suspend () -> Unit, val onForm: (PlanForm) -> Unit, val onError: (String) -> Unit)

private suspend fun toggle(
    planning: WorkflowPlanningOperations,
    plan: WorkflowPlan,
    reload: suspend () -> Unit,
    onError: (String) -> Unit,
) {
    attempt("update_failed") {
        planning.update(plan.id, plan.revision, plan.draft.copy(enabled = !plan.draft.enabled), Instant.now())
    }?.let(onError)
    reload()
}

private suspend fun remove(
    planning: WorkflowPlanningOperations,
    plan: WorkflowPlan,
    reload: suspend () -> Unit,
    onError: (String) -> Unit,
) {
    attempt("delete_failed") { planning.delete(plan.id, plan.revision) }?.let(onError)
    reload()
}

/** Ordinary failures become the stable [code]; coroutine cancellation is never shown as a UI error. */
private suspend fun attempt(code: String, block: suspend () -> Unit): String? = try {
    block()
    null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    code
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun PlanRowView(plan: WorkflowPlan, onToggle: () -> Unit, onDelete: () -> Unit) {
    Text(
        "next=${plan.nextAt} last=${plan.lastAt} skipped=${plan.skipped} enabled=${plan.draft.enabled}",
        modifier = Modifier.testTag("schedule-${plan.id}"),
    )
    TextButton(onClick = onToggle, modifier = Modifier.testTag("schedule-toggle-${plan.id}")) { Text("启停") }
    TextButton(onClick = onDelete, modifier = Modifier.testTag("schedule-delete-${plan.id}")) { Text("删除") }
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ScheduleFormFields(form: PlanForm, onChange: (PlanForm) -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        maxItemsInEachRow = 3,
    ) {
        AutomationScheduleKind.entries.forEach { kind ->
            TextButton(
                onClick = { onChange(form.copy(fields = form.fields.copy(kind = kind))) },
                modifier = Modifier.testTag("schedule-kind-${kind.name.lowercase()}"),
            ) { Text(if (form.fields.kind == kind) "[${kind.name}]" else kind.name) }
        }
    }
    if (form.fields.kind != AutomationScheduleKind.INTERVAL) {
        OutlinedTextField(value = form.fields.time, onValueChange = {
            onChange(form.copy(fields = form.fields.copy(time = it)))
        }, label = { Text("时刻") }, modifier = Modifier.fillMaxWidth().testTag("schedule-time"))
    }
    when (form.fields.kind) {
        AutomationScheduleKind.WEEKLY -> OutlinedTextField(
            value = form.fields.weekday,
            onValueChange = { onChange(form.copy(fields = form.fields.copy(weekday = it))) },
            label = { Text("星期 0-6") },
            modifier = Modifier.fillMaxWidth().testTag("schedule-weekday"),
        )

        AutomationScheduleKind.MONTHLY -> OutlinedTextField(
            value = form.fields.dayOfMonth,
            onValueChange = { onChange(form.copy(fields = form.fields.copy(dayOfMonth = it))) },
            label = { Text("月日") },
            modifier = Modifier.fillMaxWidth().testTag("schedule-day"),
        )

        AutomationScheduleKind.INTERVAL -> OutlinedTextField(
            value = form.fields.intervalMinutes,
            onValueChange = { onChange(form.copy(fields = form.fields.copy(intervalMinutes = it))) },
            label = { Text("间隔分钟") },
            modifier = Modifier.fillMaxWidth().testTag("schedule-interval"),
        )

        AutomationScheduleKind.ONCE -> OutlinedTextField(
            value = form.fields.date,
            onValueChange = { onChange(form.copy(fields = form.fields.copy(date = it))) },
            label = { Text("日期 YYYY-MM-DD") },
            modifier = Modifier.fillMaxWidth().testTag("schedule-date"),
        )

        else -> Unit
    }
    ScheduleExtras(form, onChange)
}

@Suppress("ktlint:standard:function-naming") // Compose UI builder names use PascalCase.
@Composable
private fun ScheduleExtras(form: PlanForm, onChange: (PlanForm) -> Unit) {
    OutlinedTextField(
        value = form.fields.timezone,
        onValueChange = { onChange(form.copy(fields = form.fields.copy(timezone = it))) },
        label = { Text("时区(可选)") },
        modifier = Modifier.fillMaxWidth().testTag("schedule-timezone"),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        AutomationCatchUp.entries.forEach { catchUp ->
            TextButton(
                onClick = { onChange(form.copy(catchUp = catchUp)) },
                modifier = Modifier.testTag("schedule-catchup-${catchUp.name.lowercase()}"),
            ) { Text(if (form.catchUp == catchUp) "[${catchUp.name}]" else catchUp.name) }
        }
    }
    Row {
        Checkbox(checked = form.enabled, onCheckedChange = {
            onChange(form.copy(enabled = it))
        }, modifier = Modifier.testTag("schedule-enabled"))
        Text("启用")
    }
}

private suspend fun createPlan(planning: WorkflowPlanningOperations, definitionId: String, triggerId: String, form: PlanForm): String? =
    attempt("create_failed") {
        planning.create(
            WorkflowPlanDraft(definitionId, triggerId, form.toSchedule(), form.catchUp, form.enabled),
            Instant.now(),
        )
    }

/** Only the fields the chosen kind accepts; invalid numbers stay null so server validation fails honestly. */
internal fun PlanForm.toSchedule(): AutomationSchedule {
    val kind = fields.kind
    val timezone = fields.timezone.trim().ifEmpty { null }
    return when (kind) {
        AutomationScheduleKind.DAILY -> AutomationSchedule(kind = kind, time = fields.time.trim(), timezone = timezone)

        AutomationScheduleKind.WEEKDAYS -> AutomationSchedule(kind = kind, time = fields.time.trim(), timezone = timezone)

        AutomationScheduleKind.WEEKLY -> AutomationSchedule(
            kind = kind,
            time = fields.time.trim(),
            weekday = fields.weekday.trim().toIntOrNull(),
            timezone = timezone,
        )

        AutomationScheduleKind.MONTHLY -> AutomationSchedule(
            kind = kind,
            time = fields.time.trim(),
            dayOfMonth = fields.dayOfMonth.trim().toIntOrNull(),
            timezone = timezone,
        )

        AutomationScheduleKind.INTERVAL -> AutomationSchedule(
            kind = kind,
            time = "",
            intervalMinutes = fields.intervalMinutes.trim().toIntOrNull(),
        )

        AutomationScheduleKind.ONCE -> AutomationSchedule(
            kind = kind,
            time = fields.time.trim(),
            date = fields.date.trim().ifEmpty { null },
            timezone = timezone,
        )
    }
}

/** Trigger ids without an existing plan row; an existing row is maintained via update/delete. */
internal fun unoccupiedTriggerIds(triggerIds: List<String>, plans: List<WorkflowPlan>): List<String> =
    triggerIds.filter { id -> plans.none { it.draft.triggerId == id } }

internal fun scheduleTriggerIdsOf(nodes: List<WorkflowNode>): List<String> = nodes.filter { node ->
    (node.action as? WorkflowAction.Trigger)?.kind == WorkflowTrigger.SCHEDULE
}.map { it.id }
