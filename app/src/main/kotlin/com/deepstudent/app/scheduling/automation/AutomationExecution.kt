package com.deepstudent.app.scheduling.automation

import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * The one owner of every automation action the app runs: a durable run id maps to exactly one child Job
 * on the process scope, registered before the action runs and removed when the child finishes. A manual start can
 * therefore outlive the page that asked for it, while an explicit cancel still stops that same action.
 */
internal class AutomationExecution(private val scope: CoroutineScope) {
    private val jobs = ConcurrentHashMap<String, Job>()

    /** Registers the child before [action], even when cancellation beats its first dispatch. */
    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    suspend fun start(runId: String, action: suspend () -> ScheduledWorkOutcome): Deferred<ScheduledWorkOutcome> =
        withContext(NonCancellable) {
            val registered = CompletableDeferred<Unit>()
            val child = scope.async(start = CoroutineStart.ATOMIC) {
                withContext(NonCancellable) { registered.await() }
                action()
            }
            jobs[runId] = child
            child.invokeOnCompletion { jobs.remove(runId, child) }
            registered.complete(Unit)
            child
        }

    /** Whether the owning process scope can still accept and finish an action. */
    fun accepts(): Boolean = scope.coroutineContext[Job]?.isActive ?: true

    /** Stops and joins exactly this run's Job; answers whether this owner had one registered. */
    suspend fun cancelAndJoin(runId: String): Boolean {
        val job = jobs[runId] ?: return false
        job.cancelAndJoin()
        return true
    }
}

/**
 * Runs and settles one claimed action. Both entry points share [AutomationExecution], so a manual start and
 * a Worker wait on the same child Job; only the manual one hands its durable run id back early.
 */
internal class AutomationActionRunner(
    private val store: SqlAutomationStore,
    private val actions: AutomationActionPort,
    private val clock: WallClock,
    private val execution: AutomationExecution,
    private val remember: (String) -> Unit,
    private val agentSettlement: AutomationAgentSettlement,
) {
    /** Waits for an action the caller must observe: the platform Worker and the legacy waiting runNow. */
    suspend fun execute(claim: AutomationClaim): ScheduledWorkOutcome {
        remember(claim.run.automationId)
        val child = try {
            execution.start(claim.run.id) { runActionBody(claim) }
        } catch (cancelled: CancellationException) {
            // The scope refused the action: never leave our own attempt RUNNING without a Job.
            withContext(NonCancellable) { settleInterrupted(claim) }
            throw cancelled
        }
        return try {
            child.await()
        } catch (cancelled: CancellationException) {
            // The parent (Android Worker) stopped us: never leave our own action running. A requested
            // cancel already wrote CANCELLED; otherwise the RUNNING attempt becomes INTERRUPTED.
            withContext(NonCancellable) {
                child.cancelAndJoin()
                settleInterrupted(claim)
            }
            throw cancelled
        } catch (failure: Exception) {
            ScheduledWorkOutcome.Failed
        }
    }

    /**
     * Hands the durable run id back as soon as the Job is registered. A scope that stopped before the
     * registration settles the claim instead of leaving a RUNNING attempt nobody can reach.
     */
    suspend fun startManual(claim: AutomationClaim, onSettled: suspend () -> Unit): String {
        remember(claim.run.automationId)
        val child = try {
            execution.start(claim.run.id) { runManualAction(claim, onSettled) }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { settleInterrupted(claim) }
            throw cancelled
        }
        if (child.isCancelled) {
            // A stopped scope can cancel the child before it reaches its own settlement.
            withContext(NonCancellable) { settleInterrupted(claim) }
            throw CancellationException("automation scope stopped after the manual claim")
        }
        return claim.run.id
    }

    private suspend fun runManualAction(claim: AutomationClaim, onSettled: suspend () -> Unit): ScheduledWorkOutcome {
        val outcome = try {
            runActionBody(claim)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { settleInterrupted(claim) }
            throw cancelled
        }
        currentCoroutineContext().ensureActive()
        runCatching { onSettled() }.onFailure { if (it is CancellationException) throw it }
        return outcome
    }

    private suspend fun runActionBody(started: AutomationClaim): ScheduledWorkOutcome {
        currentCoroutineContext().ensureActive()
        val before = store.getRun(started.run.id) ?: return ScheduledWorkOutcome.Done
        if (before.attempt.owner != started.run.attempt.owner || before.status != AutomationRunStatus.RUNNING) {
            return ScheduledWorkOutcome.Done
        }
        val outcome = try {
            actions.perform(started)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A still-owned RUNNING attempt never stays RUNNING on an unexpected action failure. The code
            // is fixed and carries no exception text or prompt body.
            settleFailed(started)
            return ScheduledWorkOutcome.Failed
        }
        if (!settle(started, outcome)) return ScheduledWorkOutcome.Failed
        val status = store.getRun(started.run.id)?.status
        return if (status == AutomationRunStatus.RETRYING) ScheduledWorkOutcome.Retry else ScheduledWorkOutcome.Done
    }

    /** Fixed, non-sensitive failure marker for an action that threw while its attempt was still live. */
    suspend fun settleInterrupted(claim: AutomationClaim) {
        val current = store.getRun(claim.run.id) ?: return
        if (current.attempt.attempt != claim.run.attempt.attempt) return
        if (current.attempt.owner != claim.run.attempt.owner) return
        if (current.status != AutomationRunStatus.RUNNING) return
        store.finish(claim, AutomationRunStatus.ERROR, current.delivery.copy(error = INTERRUPTED), clock.now())
    }

    private suspend fun settleFailed(started: AutomationClaim) {
        val current = store.getRun(started.run.id) ?: return
        if (current.attempt.attempt != started.run.attempt.attempt) return
        if (current.attempt.owner != started.run.attempt.owner) return
        if (current.status != AutomationRunStatus.RUNNING) return
        store.finish(started, AutomationRunStatus.ERROR, current.delivery.copy(error = ACTION_FAILED), clock.now())
    }

    /**
     * An `agent_turn` always settles through its single owner, which keeps the run fence, the version
     * gate, the in-run retry budget and the terminal receipt. A notify action keeps the plain refresh of
     * its two delivered channels.
     */
    private suspend fun settle(started: AutomationClaim, outcome: AutomationActionOutcome): Boolean =
        if (started.definition.draft.action == AutomationAction.AGENT_TURN) {
            agentSettlement.finish(started, outcome)
        } else if (outcome.retryable) {
            store.retryOrFinish(started, outcome.status, outcome.delivery, clock.now())
        } else {
            store.finish(started, outcome.status, outcome.delivery, clock.now())
        }

    private companion object {
        const val INTERRUPTED = "AUTOMATION_INTERRUPTED"
        const val ACTION_FAILED = MainAutomationSchedules.ACTION_FAILED
    }
}
