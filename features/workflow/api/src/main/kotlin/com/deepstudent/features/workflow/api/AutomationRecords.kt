package com.deepstudent.features.workflow.api

import java.time.Instant

enum class AutomationAction { NOTIFY, AGENT_TURN }

enum class AutomationSessionMode { ISOLATED, NAMED }

data class AutomationAgent(
    val prompt: String? = null,
    val sessionMode: AutomationSessionMode? = null,
    val modelId: String? = null,
    val heartbeat: Boolean = false,
    val trustedProfileJson: String? = null,
) {
    override fun toString(): String = "AutomationAgent(prompt=<redacted>, sessionMode=$sessionMode, modelId=$modelId, " +
        "heartbeat=$heartbeat, trustedProfileJson=<redacted>)"
}

data class AutomationOptions(
    val catchUp: AutomationCatchUp = AutomationCatchUp.RUN_ONCE,
    val maxRetries: Int = 2,
    val retryBackoffSeconds: Int = 60,
    val timeoutSeconds: Int = 600,
)

data class AutomationDraft(
    val name: String,
    val schedule: AutomationSchedule,
    val prompt: String,
    val enabled: Boolean,
    val action: AutomationAction,
    val agent: AutomationAgent? = null,
    val options: AutomationOptions = AutomationOptions(),
    val sourceSessionId: String = "",
) {
    override fun toString(): String =
        "AutomationDraft(name=<redacted>, schedule=$schedule, prompt=<redacted>, enabled=$enabled, action=$action, " +
            "agent=$agent, options=$options)"
}

data class AutomationTiming(val createdAt: Instant, val updatedAt: Instant, val lastRunAt: Instant?, val nextRunAt: Instant?)

data class AutomationDefinition(
    val id: String,
    val version: Long,
    val draft: AutomationDraft,
    val timing: AutomationTiming,
    val agentSessionId: String?,
)

data class AutomationToggle(val definition: AutomationDefinition, val runningRunIds: List<String>)

enum class AutomationRunStatus {
    QUEUED,
    RUNNING,
    RETRYING,
    SUCCESS,
    ERROR,
    TIMEOUT,
    HEARTBEAT_OK,
    SPAWN_ERROR,
    CANCELLED,
    SKIPPED,
}

enum class AutomationTrigger { SCHEDULE, MANUAL, RETRY, RECOVERY }

data class AutomationAttempt(
    val attempt: Int,
    val maxAttempts: Int,
    val owner: String?,
    val claimedAt: Instant?,
    val leaseExpiresAt: Instant?,
    val retryRequested: Boolean,
)

data class AutomationRunTimes(
    val scheduledFor: Instant,
    val createdAt: Instant,
    val updatedAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val nextAttemptAt: Instant?,
)

data class AutomationDelivery(val sessionId: String?, val markers: List<String>, val summary: String?, val error: String?) {
    override fun toString(): String = "AutomationDelivery(sessionId=$sessionId, markers=$markers, summary=<redacted>, error=<redacted>)"
}

data class AutomationRun(
    val id: String,
    val automationId: String,
    val dedupeKey: String,
    val trigger: AutomationTrigger,
    val status: AutomationRunStatus,
    val attempt: AutomationAttempt,
    val times: AutomationRunTimes,
    val delivery: AutomationDelivery,
)

data class AutomationClaim(val definition: AutomationDefinition, val run: AutomationRun)
