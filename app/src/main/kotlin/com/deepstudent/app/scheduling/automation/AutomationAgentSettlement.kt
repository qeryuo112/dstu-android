package com.deepstudent.app.scheduling.automation

import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.data.automation.AgentFence
import com.deepstudent.features.workflow.data.automation.AgentSettlement
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The one owner of an `agent_turn` terminal settlement. It maps one action outcome onto the frozen
 * `automation-runtime.ts:518–576` semantics and lets the data layer keep the run fence, the definition
 * version gate, the in-run retry schedule and the terminal receipt in a single transaction.
 *
 * Only a genuinely terminal, non-silent failure or success owes `notification_pending`; an attempt that
 * still has retries left stays inside the same run and owes nothing yet. Cancellation and a sentinel
 * `HEARTBEAT_OK` stay silent. A dedicated heartbeat that reports real work gets one direct notification
 * attempt instead of a queued receipt.
 */
internal class AutomationAgentSettlement(
    private val store: SqlAutomationStore,
    private val clock: WallClock,
    private val actions: AutomationActionPort,
    private val logger: Logger = NoopLogger,
) {
    /** Settles [outcome] for the claimed agent run; returns whether the run was durably settled. */
    suspend fun finish(claim: AutomationClaim, outcome: AutomationActionOutcome): Boolean {
        if (claim.definition.draft.action != AutomationAction.AGENT_TURN) return false
        val named = claim.definition.draft.agent?.sessionMode == AutomationSessionMode.NAMED
        val successful = outcome.status == AutomationRunStatus.SUCCESS || outcome.status == AutomationRunStatus.HEARTBEAT_OK
        val settlement = AgentSettlement(
            claim = claim,
            status = outcome.status,
            delivery = outcome.delivery,
            now = clock.now(),
            expectedVersion = claim.definition.version,
            pendingMarker = pendingMarkerFor(claim, outcome),
            staleCode = MainAutomationSchedules.ADMISSION_STALE,
        )
        val fence = AgentFence(namedSessionId = outcome.delivery.sessionId?.takeIf { named && successful })
        val settled = store.finishAgent(settlement, fence, allowRetry = outcome.retryable)
        if (settled && outcome.status == AutomationRunStatus.SUCCESS && dedicatedHeartbeat(claim)) {
            // Frozen dedicated-heartbeat path: a non-sentinel result is announced once, not replayed later.
            announceDirectly(claim, outcome)
        }
        return settled
    }

    /**
     * The receipt a terminal outcome owes: a real terminal failure or a normal success of an ordinary
     * definition. A dedicated heartbeat is silent in every terminal state (frozen
     * `automation-runtime.ts:519,541,567`): only real work in its summary is announced, once and directly.
     */
    private fun pendingMarkerFor(claim: AutomationClaim, outcome: AutomationActionOutcome): String? = when {
        outcome.status == AutomationRunStatus.CANCELLED -> null
        outcome.status == AutomationRunStatus.HEARTBEAT_OK -> null
        dedicatedHeartbeat(claim) -> null
        else -> NOTIFICATION_PENDING
    }

    private fun dedicatedHeartbeat(claim: AutomationClaim): Boolean = claim.definition.draft.agent?.heartbeat == true

    /**
     * One direct notification for a dedicated heartbeat. It never becomes a queued receipt and never
     * overwrites the agent's terminal state: a channel failure is only logged, a cancellation propagates.
     */
    private suspend fun announceDirectly(claim: AutomationClaim, outcome: AutomationActionOutcome) {
        val body = outcome.delivery.summary.orEmpty()
        val run = store.getRun(claim.run.id) ?: return
        // Only the run this pass really settled, still SUCCESS for the same attempt, may be marked.
        if (run.attempt.attempt != claim.run.attempt.attempt) return
        if (run.status != AutomationRunStatus.SUCCESS) return
        val shown = try {
            withContext(Dispatchers.IO) { actions.notifyTerminal(run.id, claim.definition.draft.name, body) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            log(run.id, "heartbeat_notice_failed")
            return
        }
        if (!shown) {
            log(run.id, "heartbeat_notice_refused")
            return
        }
        store.markDelivery(run, NOTIFICATION, present = true, alsoClear = NOTIFICATION_PENDING)
        log(run.id, "heartbeat_notice")
    }

    private fun log(runId: String, result: String) {
        logger.info(
            "automation.settlement",
            com.deepstudent.core.common.json.JsonValue.obj(
                "owner" to com.deepstudent.core.common.json.JsonValue.text(OWNER),
                "runId" to com.deepstudent.core.common.json.JsonValue.text(runId),
                "result" to com.deepstudent.core.common.json.JsonValue.text(result),
            ),
        )
    }

    private companion object {
        const val NOTIFICATION_PENDING = "notification_pending"
        const val NOTIFICATION = "notification"
        const val OWNER = "workflow.automation.settlement"
    }
}
