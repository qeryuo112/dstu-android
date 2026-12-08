package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuErrorKind
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationAgent
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.api.AutomationTiming
import com.deepstudent.platform.database.SqlRow

internal object AutomationDefinitionMapping {
    const val COLUMNS =
        "id,name,schedule_json,prompt,enabled,created_at,updated_at,source_session_id,last_run_at,next_run_at," +
            "action_type,heartbeat,agent_prompt,session_mode,model_id,agent_session_id,catch_up_policy," +
            "max_retries,retry_backoff_seconds,timeout_seconds,trusted_profile_json,version"

    private const val MAX_NAME_CODE_POINTS = 100
    private const val MAX_PROMPT_CODE_POINTS = 4_000
    private const val MAX_RETRIES = 10
    private const val MIN_BACKOFF_SECONDS = 5
    private const val MAX_BACKOFF_SECONDS = 86_400
    private const val MIN_TIMEOUT_SECONDS = 30
    private const val MAX_TIMEOUT_SECONDS = 3_600

    fun decode(row: SqlRow): AutomationDefinition {
        val action = if (row.text(10) == "agent_turn") AutomationAction.AGENT_TURN else AutomationAction.NOTIFY
        val agent = if (action == AutomationAction.AGENT_TURN) decodeAgent(row) else null
        return AutomationDefinition(
            id = row.text(0),
            version = row.long(21),
            draft = AutomationDraft(
                name = row.text(1),
                schedule = AutomationScheduleCodec.decode(row.text(2)),
                prompt = row.text(3),
                enabled = row.long(4) != 0L,
                action = action,
                agent = agent,
                options = AutomationOptions(
                    catchUp = decodeCatchUp(row.text(16)),
                    maxRetries = row.long(17).toInt(),
                    retryBackoffSeconds = row.long(18).toInt(),
                    timeoutSeconds = row.long(19).toInt(),
                ),
                sourceSessionId = row.text(7),
            ),
            timing = AutomationTiming(
                createdAt = AutomationTimestamps.parse(row.text(5)),
                updatedAt = AutomationTimestamps.parse(row.text(6)),
                lastRunAt = nullableText(row, 8)?.let(AutomationTimestamps::parse),
                nextRunAt = nullableText(row, 9)?.let(AutomationTimestamps::parse),
            ),
            agentSessionId = nullableText(row, 15),
        )
    }

    fun normalizeDraft(draft: AutomationDraft): AutomationDraft {
        val name = draft.name.trim()
        if (name.codePointCount(0, name.length) !in 1..MAX_NAME_CODE_POINTS) invalid("name")
        val prompt = draft.prompt.trim()
        if (prompt.codePointCount(0, prompt.length) !in 1..MAX_PROMPT_CODE_POINTS) invalid("prompt")
        val options = draft.options
        if (options.maxRetries !in 0..MAX_RETRIES) invalid("max_retries")
        if (options.retryBackoffSeconds !in MIN_BACKOFF_SECONDS..MAX_BACKOFF_SECONDS) invalid("retry_backoff_seconds")
        if (options.timeoutSeconds !in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS) invalid("timeout_seconds")
        return draft.copy(name = name, prompt = prompt, agent = normalizeAgent(draft.action, draft.agent))
    }

    fun encodeTrustedProfile(agent: AutomationAgent?): String? = agent?.trustedProfileJson

    fun scheduleJson(schedule: AutomationSchedule): String = AutomationScheduleCodec.encode(schedule)

    fun invalid(field: String): Nothing = throw DstuException(
        DstuError("AUTOMATION_INVALID", DstuErrorKind.VALIDATION, "automation input is invalid", mapOf("field" to field)),
    )

    private fun decodeAgent(row: SqlRow): AutomationAgent = AutomationAgent(
        prompt = nullableText(row, 12),
        sessionMode = decodeSessionMode(nullableText(row, 13)),
        modelId = nullableText(row, 14),
        heartbeat = row.long(11) != 0L,
        trustedProfileJson = nullableText(row, 20),
    )

    private fun decodeCatchUp(raw: String): AutomationCatchUp = when (raw) {
        "skip" -> AutomationCatchUp.SKIP
        "catch_up_all" -> AutomationCatchUp.CATCH_UP_ALL
        else -> AutomationCatchUp.RUN_ONCE
    }

    private fun decodeSessionMode(raw: String?): AutomationSessionMode? = when (raw) {
        "named" -> AutomationSessionMode.NAMED
        "isolated" -> AutomationSessionMode.ISOLATED
        else -> null
    }

    private fun normalizeAgent(action: AutomationAction, agent: AutomationAgent?): AutomationAgent? =
        if (action == AutomationAction.NOTIFY) normalizeNotifyAgent(agent) else normalizeTurnAgent(agent)

    private fun normalizeNotifyAgent(agent: AutomationAgent?): AutomationAgent? {
        if (agent != null && hasAgentFields(agent)) invalid("agent")
        return agent?.trustedProfileJson?.let { AutomationAgent(trustedProfileJson = it) }
    }

    private fun hasAgentFields(agent: AutomationAgent): Boolean =
        agent.prompt != null || agent.sessionMode != null || agent.modelId != null || agent.heartbeat

    private fun normalizeTurnAgent(agent: AutomationAgent?): AutomationAgent? {
        if (agent == null) return null
        val prompt = agent.prompt?.trim()?.takeIf { it.isNotEmpty() }
        if (prompt != null && prompt.codePointCount(0, prompt.length) > MAX_PROMPT_CODE_POINTS) invalid("agent_prompt")
        return agent.copy(
            prompt = prompt,
            modelId = agent.modelId?.trim()?.takeIf { it.isNotEmpty() },
            trustedProfileJson = agent.trustedProfileJson?.takeIf { it.isNotBlank() },
        )
    }

    private fun nullableText(row: SqlRow, index: Int): String? = if (row.isNull(index)) null else row.text(index)
}
