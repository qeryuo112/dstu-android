package com.deepstudent.features.workflow.data.automation

import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.backend.schedule.AutomationDisposition
import com.deepstudent.platform.database.SqlValue
import java.time.Instant

internal object AutomationWriteArgs {
    fun actionText(action: AutomationAction): String = if (action == AutomationAction.AGENT_TURN) "agent_turn" else "notify"

    fun sessionModeText(mode: AutomationSessionMode?): String? = when (mode) {
        AutomationSessionMode.NAMED -> "named"
        AutomationSessionMode.ISOLATED -> "isolated"
        null -> null
    }

    fun retainedAgentSessionId(draft: AutomationDraft, previous: String?): String? {
        if (draft.action == AutomationAction.NOTIFY) return null
        return if (draft.agent?.sessionMode == AutomationSessionMode.NAMED) previous else null
    }

    fun scheduledRunArgs(
        runId: String,
        definition: AutomationDefinition,
        scheduledFor: Instant,
        disposition: AutomationDisposition,
        owner: String,
        now: Instant,
    ): List<SqlValue> = runArgs(
        RunArgs(
            runId = runId,
            definition = definition,
            dedupeKey = "schedule:${definition.id}:${AutomationTimestamps.format(scheduledFor)}",
            trigger = "schedule",
            scheduledFor = scheduledFor,
            disposition = disposition,
            owner = owner,
            now = now,
        ),
    )

    fun manualRunArgs(runId: String, definition: AutomationDefinition, owner: String, now: Instant): List<SqlValue> = runArgs(
        RunArgs(
            runId = runId,
            definition = definition,
            dedupeKey = "manual:$runId",
            trigger = "manual",
            scheduledFor = now,
            disposition = AutomationDisposition.RUN,
            owner = owner,
            now = now,
        ),
    )

    private fun runArgs(input: RunArgs, retryRequested: Boolean = input.trigger == "manual"): List<SqlValue> {
        val skipped = input.disposition == AutomationDisposition.SKIP
        val status = if (skipped) "skipped" else "running"
        val now = input.now
        return listOf(
            SqlValue.Text(input.runId),
            SqlValue.Text(input.definition.id),
            SqlValue.Text(input.dedupeKey),
            SqlValue.Text(input.trigger),
            SqlValue.Text(AutomationTimestamps.format(input.scheduledFor)),
            SqlValue.Text(status),
            SqlValue.Integer(1L),
            SqlValue.Integer((input.definition.draft.options.maxRetries + 1).toLong()),
            SqlValue.Text(input.owner),
            SqlValue.Text(AutomationTimestamps.format(now)),
            optionalTimestamp(if (skipped) null else now.plusSeconds(leaseSeconds(input.definition))),
            optionalTimestamp(if (skipped) null else now),
            optionalTimestamp(if (skipped) now else null),
            SqlValue.Null,
            SqlValue.Null,
            SqlValue.Text("[]"),
            SqlValue.Null,
            SqlValue.Null,
            SqlValue.Text(AutomationTimestamps.format(now)),
            SqlValue.Text(AutomationTimestamps.format(now)),
            SqlValue.Integer(if (retryRequested) 1L else 0L),
        )
    }

    private data class RunArgs(
        val runId: String,
        val definition: AutomationDefinition,
        val dedupeKey: String,
        val trigger: String,
        val scheduledFor: Instant,
        val disposition: AutomationDisposition,
        val owner: String,
        val now: Instant,
    )

    fun leaseSeconds(definition: AutomationDefinition): Long = definition.draft.options.timeoutSeconds.toLong() + 60L

    fun trustedProfileArg(draft: AutomationDraft, previousProfile: String? = null): SqlValue {
        if (draft.action == AutomationAction.NOTIFY) return SqlValue.Null
        val value = draft.agent?.trustedProfileJson ?: previousProfile
        return value?.let { SqlValue.Text(it) } ?: SqlValue.Null
    }

    fun optionalTimestamp(value: Instant?): SqlValue = value?.let { SqlValue.Text(AutomationTimestamps.format(it)) } ?: SqlValue.Null

    fun createArgs(id: String, draft: AutomationDraft, nextRunAt: Instant?, now: Instant): List<SqlValue> = listOf(
        SqlValue.Text(id),
        SqlValue.Text(draft.name),
        SqlValue.Text(AutomationDefinitionMapping.scheduleJson(draft.schedule)),
        SqlValue.Text(draft.prompt),
        SqlValue.Integer(if (draft.enabled) 1L else 0L),
        SqlValue.Text(AutomationTimestamps.format(now)),
        SqlValue.Text(AutomationTimestamps.format(now)),
        SqlValue.Text(draft.sourceSessionId),
        SqlValue.Null,
        optionalTimestamp(nextRunAt),
        SqlValue.Text(actionText(draft.action)),
        SqlValue.Integer(if (draft.agent?.heartbeat == true) 1L else 0L),
    ) + agentArgs(draft, previousAgentSessionId = null) + listOf(
        SqlValue.Text(draft.options.catchUp.name.lowercase()),
        SqlValue.Integer(draft.options.maxRetries.toLong()),
        SqlValue.Integer(draft.options.retryBackoffSeconds.toLong()),
        SqlValue.Integer(draft.options.timeoutSeconds.toLong()),
        trustedProfileArg(draft),
        SqlValue.Integer(1L),
    )

    fun updateArgs(
        id: String,
        expectedVersion: Long,
        draft: AutomationDraft,
        previousAgentSessionId: String?,
        previousProfile: String?,
        nextRunAt: Instant?,
        now: Instant,
    ): List<SqlValue> = listOf(
        SqlValue.Text(draft.name),
        SqlValue.Text(AutomationDefinitionMapping.scheduleJson(draft.schedule)),
        SqlValue.Text(draft.prompt),
        SqlValue.Text(actionText(draft.action)),
    ) + agentArgs(draft, previousAgentSessionId) + listOf(
        SqlValue.Text(draft.options.catchUp.name.lowercase()),
        SqlValue.Integer(draft.options.maxRetries.toLong()),
        SqlValue.Integer(draft.options.retryBackoffSeconds.toLong()),
        SqlValue.Integer(draft.options.timeoutSeconds.toLong()),
        optionalTimestamp(nextRunAt),
        trustedProfileArg(draft, previousProfile),
        SqlValue.Text(AutomationTimestamps.format(now)),
        SqlValue.Text(id),
        SqlValue.Integer(expectedVersion),
    )

    fun agentArgs(draft: AutomationDraft, previousAgentSessionId: String?): List<SqlValue> = listOf(
        draft.agent?.prompt?.let { SqlValue.Text(it) } ?: SqlValue.Null,
        sessionModeText(draft.agent?.sessionMode)?.let { SqlValue.Text(it) } ?: SqlValue.Null,
        draft.agent?.modelId?.let { SqlValue.Text(it) } ?: SqlValue.Null,
        retainedAgentSessionId(draft, previousAgentSessionId)?.let { SqlValue.Text(it) } ?: SqlValue.Null,
    )
}
