package com.deepstudent.app.runtime.automation

import com.deepstudent.app.scheduling.automation.AutomationActionOutcome
import com.deepstudent.app.scheduling.automation.AutomationActionPort
import com.deepstudent.app.scheduling.automation.MainAutomationSchedules
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.api.WorkflowCallResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A graph agent turn as the current graph run actually claimed it. */
internal data class WorkflowAgentTurn(val workflowId: String, val runId: String, val nodeId: String, val prompt: String)

/**
 * Narrow graph port used by the workflow handler. It only knows the live run/node identity; the
 * Step implementation resolves its own model, session and task through [MainAutomationAgent].
 */
internal fun interface WorkflowAgentInvoker {
    suspend fun invoke(turn: WorkflowAgentTurn): WorkflowCallResult
}

/** The binding the process installs once; every absent requirement is an explicit failure, never a silent default. */
internal class WorkflowAgentStep(private val models: MainAutomationModels, private val agent: MainAutomationAgent) : WorkflowAgentInvoker {
    override suspend fun invoke(turn: WorkflowAgentTurn): WorkflowCallResult {
        currentCoroutineContext().ensureActive()
        val model = models.modelForGraph() ?: return WorkflowCallResult.Failure(MainAutomationActors.MODEL_REQUIRED)
        val result = agent.run(
            AutomationAgentRequest(
                automationId = turn.workflowId,
                runId = turn.runId,
                attempt = 1,
                mode = AutomationAgentMode.ISOLATED,
                prompt = turn.prompt,
                model = model,
                timeoutSeconds = GRAPH_TIMEOUT_SECONDS,
                nodeId = turn.nodeId,
            ),
        )
        return when (result.status) {
            AutomationAgentStatus.SUCCEEDED -> WorkflowCallResult.Success(JsonValue.text(result.summary))
            AutomationAgentStatus.CANCELLED -> WorkflowCallResult.Failure(MainAutomationActors.CANCELLED)
            AutomationAgentStatus.FAILED -> WorkflowCallResult.Failure(result.code ?: MainAutomationActors.FAILED)
        }
    }

    private companion object {
        const val GRAPH_TIMEOUT_SECONDS = 600L
    }
}

/**
 * Shared `agent_turn` action on the production chat generation. Only a definition version this
 * device allowed for its current model can run; a missing allowance fails before any provider
 * request and never consumes the scheduled slot as a success.
 */
internal class AutomationTurnActors(private val models: MainAutomationModels, private val turnAgent: MainAutomationAgent) :
    AutomationActionPort {
    /**
     * Admission for exactly this definition version and its own model request. It never submits a chat
     * turn and never writes; a missing allowance answers `false` before any durable claim exists.
     */
    override suspend fun admitted(definition: AutomationDefinition): Boolean {
        val requested = definition.draft.agent
        return models.modelForDefinition(definition.id, definition.version, requested?.modelId) != null
    }

    override suspend fun perform(claim: AutomationClaim): AutomationActionOutcome {
        currentCoroutineContext().ensureActive()
        val definition = claim.definition
        val draft = definition.draft
        val requested = definition.draft.agent
        val prompt = requested?.prompt?.trim()?.takeIf { it.isNotEmpty() } ?: draft.prompt
        val model = models.modelForDefinition(definition.id, definition.version, requested?.modelId)
            ?: throw DstuException(MainAutomationSchedules.agentModelRequired())
        val result = turnAgent.run(
            AutomationAgentRequest(
                automationId = definition.id,
                runId = claim.run.id,
                attempt = claim.run.attempt.attempt,
                mode = modeOf(requested?.sessionMode),
                prompt = prompt,
                model = model,
                timeoutSeconds = draft.options.timeoutSeconds.toLong(),
            ),
        )
        return outcome(claim, result)
    }

    private fun outcome(claim: AutomationClaim, result: AutomationAgentResult): AutomationActionOutcome {
        val sessionId = result.sessionId.takeIf { AutomationSessions.isAutomationSession(it) }
        val markers = claim.run.delivery.markers
        return when (result.status) {
            AutomationAgentStatus.SUCCEEDED ->
                if (claim.definition.draft.agent?.heartbeat == true && result.summary.trim() == HEARTBEAT_OK) {
                    AutomationActionOutcome(
                        AutomationRunStatus.HEARTBEAT_OK,
                        AutomationDelivery(sessionId, markers, result.summary, null),
                    )
                } else {
                    AutomationActionOutcome(
                        AutomationRunStatus.SUCCESS,
                        AutomationDelivery(sessionId, markers, result.summary, null),
                    )
                }

            AutomationAgentStatus.CANCELLED -> AutomationActionOutcome(
                AutomationRunStatus.CANCELLED,
                AutomationDelivery(sessionId, markers, null, result.code ?: MainAutomationActors.CANCELLED),
            )

            // A real generation failure may be retried inside its own run; the data owner still decides
            // whether an attempt remains and, only after exhaustion, writes the terminal receipt.
            AutomationAgentStatus.FAILED -> AutomationActionOutcome(
                failureStatus(result.code),
                AutomationDelivery(sessionId, markers, null, result.code ?: MainAutomationActors.FAILED),
                retryable = true,
            )
        }
    }

    /** The frozen status split of a failed turn: spawn failures never masquerade as model timeouts. */
    private fun failureStatus(code: String?): AutomationRunStatus = when (code) {
        TIMEOUT -> AutomationRunStatus.TIMEOUT
        SUBMIT_FAILED -> AutomationRunStatus.SPAWN_ERROR
        else -> AutomationRunStatus.ERROR
    }

    private fun modeOf(mode: AutomationSessionMode?): AutomationAgentMode = when (mode) {
        AutomationSessionMode.NAMED -> AutomationAgentMode.NAMED
        AutomationSessionMode.ISOLATED, null -> AutomationAgentMode.ISOLATED
    }

    private companion object {
        const val HEARTBEAT_OK = "HEARTBEAT_OK"
        const val TIMEOUT = "WORKFLOW_AGENT_TIMEOUT"
        const val SUBMIT_FAILED = "WORKFLOW_AGENT_SUBMIT_FAILED"
    }
}

internal class MainAutomationActors private constructor(val models: MainAutomationModels, agent: MainAutomationAgent) {
    val workflowAgent: WorkflowAgentInvoker = WorkflowAgentStep(models, agent)
    val actions: AutomationActionPort = AutomationTurnActors(models, agent)

    companion object {
        const val MODEL_REQUIRED = "WORKFLOW_AGENT_MODEL_REQUIRED"
        const val CANCELLED = "WORKFLOW_AGENT_CANCELLED"
        const val FAILED = "WORKFLOW_AGENT_FAILED"

        fun bind(models: MainAutomationModels, agent: MainAutomationAgent): MainAutomationActors = MainAutomationActors(models, agent)
    }
}
