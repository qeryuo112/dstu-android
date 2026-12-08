package com.deepstudent.app.scheduling.automation.ui

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationAgent
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.backend.schedule.AutomationCalendar
import com.deepstudent.features.workflow.ui.ScheduleShapeFields
import com.deepstudent.features.workflow.ui.toSchedule
import com.deepstudent.features.workflow.ui.toShapeFields
import java.time.Instant
import java.time.ZoneId

// Mirrors AutomationDefinitionMapping: name/prompt are counted in code points, not UTF-16 units.
internal const val AUTOMATION_NAME_LIMIT = 100
internal const val AUTOMATION_PROMPT_LIMIT = 4_000
internal const val AUTOMATION_MODEL_ID_LIMIT = 512
internal const val AUTOMATION_TIMEOUT_MIN = 30
internal const val AUTOMATION_TIMEOUT_MAX = 3_600
internal const val AUTOMATION_RETRY_LIMIT = 10
internal const val AUTOMATION_BACKOFF_MIN = 5
internal const val AUTOMATION_BACKOFF_MAX = 86_400

/** Agent-only text; kept apart so the general form stays small and notify never carries it. */
internal data class AutomationAgentFields(
    val sessionMode: AutomationSessionMode = AutomationSessionMode.ISOLATED,
    val modelId: String = "",
    /** A stored dedicated heartbeat definition keeps its action; this form hides the choice. */
    val actionLocked: Boolean = false,
)

/** Editable late policy and retry/timeout numbers; untouched values are replaced by the stored options. */
internal data class AutomationOptionFields(
    val timeoutSeconds: String = "600",
    val maxRetries: String = "2",
    val retryBackoffSeconds: String = "60",
    /** The contract's three late policies; shown outside the advanced fold. */
    val catchUp: AutomationCatchUp = AutomationCatchUp.RUN_ONCE,
)

/** Only business fields; schema, routes, headers, secrets, sessions and trusted policy never enter the form. */
internal data class AutomationForm(
    val name: String = "",
    val prompt: String = "",
    val action: AutomationAction = AutomationAction.NOTIFY,
    val enabled: Boolean = true,
    val schedule: ScheduleShapeFields = ScheduleShapeFields(),
    val agent: AutomationAgentFields = AutomationAgentFields(),
    val options: AutomationOptionFields = AutomationOptionFields(),
    val showOptions: Boolean = false,
) {
    val actionLocked: Boolean get() = agent.actionLocked
    val actionSwitchAllowed: Boolean get() = !actionLocked

    /** Only a brand-new notify definition starts enabled; agent turns wait for an explicit allowance. */
    val effectiveEnabled: Boolean get() = action == AutomationAction.NOTIFY && enabled

    companion object {
        fun draftForm(): AutomationForm = AutomationForm()
    }
}

/** A definition being edited together with the version the user actually saw. */
internal data class AutomationEditing(val id: String, val version: Long, val form: AutomationForm)

internal enum class AutomationFormError { NAME, PROMPT, SCHEDULE, TIMEOUT, RETRIES, BACKOFF, ACTION_LOCKED }

internal class AutomationFormException(val error: AutomationFormError) : Exception(error.name)

/**
 * Maps the form onto a draft. Editing reuses the stored definition so hidden heartbeat, trusted policy,
 * source session and option defaults survive untouched; only fields the user can see may change.
 */
internal object AutomationFormMapper {

    fun formOf(definition: AutomationDefinition): AutomationForm {
        val draft = definition.draft
        val agent = draft.agent
        return AutomationForm(
            name = draft.name,
            prompt = agent?.prompt ?: draft.prompt,
            action = draft.action,
            enabled = draft.enabled,
            schedule = draft.schedule.toShapeFields(),
            agent = AutomationAgentFields(
                sessionMode = agent?.sessionMode ?: AutomationSessionMode.ISOLATED,
                modelId = agent?.modelId.orEmpty(),
                actionLocked = agent?.heartbeat == true,
            ),
            options = AutomationOptionFields(
                timeoutSeconds = draft.options.timeoutSeconds.toString(),
                maxRetries = draft.options.maxRetries.toString(),
                retryBackoffSeconds = draft.options.retryBackoffSeconds.toString(),
                catchUp = draft.options.catchUp,
            ),
            showOptions = false,
        )
    }

    fun draft(form: AutomationForm, current: AutomationDefinition?, now: Instant, zone: ZoneId = ZoneId.systemDefault()): AutomationDraft {
        val name = requireText(form.name.trim(), AUTOMATION_NAME_LIMIT, AutomationFormError.NAME)
        val prompt = requireText(form.prompt, AUTOMATION_PROMPT_LIMIT, AutomationFormError.PROMPT)
        requireActionAllowed(form, current)
        val stored = current?.draft
        val scheduleChanged = stored == null || stored.schedule != form.schedule.toSchedule()
        val schedule = if (scheduleChanged || stored == null) validatedSchedule(form, now, zone) else stored.schedule
        return AutomationDraft(
            name = name,
            schedule = schedule,
            prompt = prompt,
            enabled = stored?.enabled ?: form.effectiveEnabled,
            action = if (form.actionLocked && stored != null) stored.action else form.action,
            agent = agent(form, stored),
            options = options(form, stored?.options ?: AutomationOptions()),
            sourceSessionId = stored?.sourceSessionId.orEmpty(),
        )
    }

    private fun requireText(value: String, limit: Int, error: AutomationFormError): String {
        if (value.isEmpty() || value.codePointCount(0, value.length) > limit) throw AutomationFormException(error)
        return value
    }

    /** A dedicated heartbeat definition keeps its action: retargeting it is a runtime decision, not a form edit. */
    private fun requireActionAllowed(form: AutomationForm, current: AutomationDefinition?) {
        if (current?.draft?.agent?.heartbeat == true && form.action != current.draft.action) {
            throw AutomationFormException(AutomationFormError.ACTION_LOCKED)
        }
    }

    /** Only a changed schedule is re-validated; an untouched expired ONCE keeps its exact stored fields. */
    private fun validatedSchedule(form: AutomationForm, now: Instant, zone: ZoneId): AutomationSchedule {
        val schedule = form.schedule.toSchedule()
        try {
            AutomationCalendar.validate(schedule, now, zone)
        } catch (invalid: DstuException) {
            if (invalid.error.code != "AUTOMATION_SCHEDULE_INVALID") throw invalid
            throw AutomationFormException(AutomationFormError.SCHEDULE)
        }
        return AutomationCalendar.normalize(schedule)
    }

    private fun options(form: AutomationForm, existing: AutomationOptions): AutomationOptions {
        // The late policy is always editable; the numeric fields only when the advanced fold is open.
        val base = if (form.showOptions) {
            form.options
        } else {
            AutomationOptionFields(
                timeoutSeconds = existing.timeoutSeconds.toString(),
                maxRetries = existing.maxRetries.toString(),
                retryBackoffSeconds = existing.retryBackoffSeconds.toString(),
                catchUp = form.options.catchUp,
            )
        }
        val timeout = base.timeoutSeconds.trim().toIntOrNull()?.takeIf { it in AUTOMATION_TIMEOUT_MIN..AUTOMATION_TIMEOUT_MAX }
            ?: throw AutomationFormException(AutomationFormError.TIMEOUT)
        val retries = base.maxRetries.trim().toIntOrNull()?.takeIf { it in 0..AUTOMATION_RETRY_LIMIT }
            ?: throw AutomationFormException(AutomationFormError.RETRIES)
        val backoff = base.retryBackoffSeconds.trim().toIntOrNull()?.takeIf { it in AUTOMATION_BACKOFF_MIN..AUTOMATION_BACKOFF_MAX }
            ?: throw AutomationFormException(AutomationFormError.BACKOFF)
        return existing.copy(
            catchUp = base.catchUp,
            timeoutSeconds = timeout,
            maxRetries = retries,
            retryBackoffSeconds = backoff,
        )
    }

    /** Notify drops the agent entirely; agent editing keeps the stored heartbeat and trusted policy object. */
    private fun agent(form: AutomationForm, existing: AutomationDraft?): AutomationAgent? {
        if (form.action != AutomationAction.AGENT_TURN) return null
        val previous = existing?.agent
        val modelId = form.agent.modelId.trim().takeIf { it.isNotEmpty() }
        if (modelId != null && modelId.length > AUTOMATION_MODEL_ID_LIMIT) throw AutomationFormException(AutomationFormError.PROMPT)
        return previous?.copy(prompt = form.prompt, sessionMode = form.agent.sessionMode, modelId = modelId)
            ?: AutomationAgent(prompt = form.prompt, sessionMode = form.agent.sessionMode, modelId = modelId)
    }
}
