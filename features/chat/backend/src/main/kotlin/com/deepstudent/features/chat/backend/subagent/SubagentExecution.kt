package com.deepstudent.features.chat.backend.subagent

import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentWork
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant

internal class SubagentParentFence(private val runtime: RuntimeTaskQuery, private val clock: WallClock) {
    suspend fun isCurrent(context: RuntimeTaskContext, parent: SubagentParent): Boolean {
        val owner = parent.owner.task
        if (owner.taskId != context.taskId || owner.generation != context.generation || context.cancelRequested) return false
        val snapshot = runtime.snapshot(owner.taskId) ?: return false
        return snapshot.ownership.generation == owner.generation && snapshot.correlationId == parent.correlationId &&
            snapshot.hasActiveLease(clock.now())
    }

    private fun RuntimeSnapshot.hasActiveLease(now: Instant) =
        state == RuntimeState.RUNNING && !execution.cancelRequested && ownership.ownerId != null &&
            ownership.leaseUntil?.isAfter(now) == true

    suspend fun ensureCurrent(context: RuntimeTaskContext, parent: SubagentParent) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(context, parent)) throw CancellationException("parent task no longer owns execution")
        currentCoroutineContext().ensureActive()
    }
}

internal class SubagentExecution(
    private val store: SubagentStore,
    private val worker: SubagentWorker,
    private val clock: WallClock,
    private val fence: SubagentParentFence,
    private val trace: SubagentTrace,
) {
    suspend fun run(context: RuntimeTaskContext, parent: SubagentParent, admission: SubagentAdmission, request: SubagentRequest) {
        val correlatedRun = admission.run.runId
        val started = trace.start()
        when (claim(context, parent, admission)) {
            Claim.CLOSED -> return

            Claim.TIMED_OUT -> settle(context, parent, correlatedRun, SubagentOutcome.Failure.TIMEOUT, started)

            Claim.STARTED -> {
                trace.record(parent, "start", "running", correlatedRun, started)
                fence.ensureCurrent(context, parent)
                val time = workerMillis(admission.deadline, request.quota.timeoutMillis)
                val outcome = if (time <= 0L) {
                    SubagentOutcome.Failure.TIMEOUT
                } else {
                    invoke(
                        SubagentWork(
                            run = admission.run,
                            kind = request.kind,
                            depth = parent.depth + 1,
                            quota = request.quota.copy(timeoutMillis = time),
                            description = request.description,
                        ),
                    )
                }
                settle(context, parent, correlatedRun, outcome, started)
            }
        }
    }

    private suspend fun claim(context: RuntimeTaskContext, parent: SubagentParent, admission: SubagentAdmission): Claim {
        while (true) {
            fence.ensureCurrent(context, parent)
            val at = clock.now()
            if (workerMillis(admission.deadline, SubagentLimits.MAX_WORKER_MILLIS, at) <= 0L) return Claim.TIMED_OUT
            when (store.start(parent.owner, admission.run.runId, at)) {
                SubagentStart.STARTED -> return Claim.STARTED
                SubagentStart.CLOSED -> return Claim.CLOSED
                SubagentStart.AT_CAPACITY -> delay(10)
            }
        }
    }

    private suspend fun invoke(work: SubagentWork): SubagentOutcome = try {
        withTimeoutOrNull(work.quota.timeoutMillis) {
            currentCoroutineContext().ensureActive()
            val output = worker.run(work)
            currentCoroutineContext().ensureActive()
            SubagentOutcome.Completed(output)
        } ?: SubagentOutcome.Failure.TIMEOUT
    } catch (failure: Exception) {
        // If this scope is still active, the failure belongs to this worker, not to its parent.
        currentCoroutineContext().ensureActive()
        SubagentOutcome.Failure.WORKER
    }

    private suspend fun settle(
        context: RuntimeTaskContext,
        parent: SubagentParent,
        runId: String,
        outcome: SubagentOutcome,
        started: Long,
    ) {
        fence.ensureCurrent(context, parent)
        val coroutine = currentCoroutineContext()
        val applied = store.finish(parent.owner, runId, outcome, clock.now()) { coroutine.isActive && !context.cancelRequested }
        if (applied) {
            trace.record(parent, "settle", outcome.diagnostic(), runId, started)
        } else {
            fence.ensureCurrent(context, parent)
        }
    }

    private fun workerMillis(deadline: Instant, requested: Long, now: Instant = clock.now()): Long {
        if (!deadline.isAfter(now)) return 0L
        val cap = Duration.ofMillis(minOf(requested, SubagentLimits.MAX_WORKER_MILLIS))
        return minOf(cap, Duration.between(now, deadline)).toMillis()
    }

    private enum class Claim { STARTED, CLOSED, TIMED_OUT }
}

private fun SubagentOutcome.diagnostic(): String = when (this) {
    is SubagentOutcome.Completed -> "completed"
    is SubagentOutcome.Failure -> code
    SubagentOutcome.Cancelled -> "cancelled"
}
