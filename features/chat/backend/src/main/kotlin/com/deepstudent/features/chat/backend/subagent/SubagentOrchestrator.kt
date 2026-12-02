package com.deepstudent.features.chat.backend.subagent

import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.MonotonicClock
import com.deepstudent.core.common.time.SystemMonotonicClock
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentDenial
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentQuery
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentResult
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.services.runtime.api.RuntimeRecordKey
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** Runs only inside the caller's parent handler; neither resumes nor launches independent work. */
class SubagentOrchestrator(
    private val store: SubagentStore,
    private val runtime: RuntimeTaskQuery,
    worker: SubagentWorker,
    private val clock: WallClock,
    logger: Logger = NoopLogger,
    parallelism: Int = SubagentLimits.MAX_PARALLEL,
    monotonicClock: MonotonicClock = SystemMonotonicClock,
) {
    private val fence = SubagentParentFence(runtime, clock)
    private val trace = SubagentTrace(logger, monotonicClock)
    private val execution = SubagentExecution(store, worker, clock, fence, trace)
    private val permits = Semaphore(parallelism.also { require(it in 1..SubagentLimits.MAX_PARALLEL) })

    suspend fun run(context: RuntimeTaskContext, parent: SubagentParent, requests: List<SubagentRequest>): List<SubagentResult> {
        val started = trace.start()
        val batch = requests.take(SubagentLimits.MAX_ACTIVE_CHILDREN + 1)
        val admissions = admit(context, parent, batch, started)
        val newWork = admissions.zip(batch).filter { (admission, _) -> admission.inserted }
        try {
            executeBatch(context, parent, newWork)
        } catch (cancelled: CancellationException) {
            try {
                withContext(NonCancellable) {
                    store.cancel(parent.owner, newWork.map { it.first.run.runId }, clock.now()).forEach { runId ->
                        trace.record(parent, "settle", "cancelled", runId, started)
                    }
                }
            } catch (failure: Exception) {
                trace.record(parent, "settle", "storage_failed", started = started)
                cancelled.addSuppressed(failure)
            }
            throw cancelled
        }
        return admissions.map { checkNotNull(store.result(parent.owner, it.run.runId)) }
    }

    suspend fun results(query: SubagentQuery): List<SubagentResult> = if (canRead(query.owner)) store.results(query) else emptyList()

    suspend fun inbox(query: SubagentQuery): List<SubagentResult> = if (canRead(query.owner)) store.inbox(query) else emptyList()

    suspend fun deliver(owner: SubagentOwner, runId: String): SubagentDelivery {
        RuntimeRecordKey.parse(runId)
        val start = trace.start()
        val snapshot = runtime.snapshot(owner.task.taskId)
        val delivered = if (snapshot?.ownership?.generation == owner.task.generation) {
            store.deliver(owner, runId, clock.now())
        } else {
            SubagentDelivery.REJECTED
        }
        trace.record(owner, snapshot?.correlationId, "deliver", delivered.name.lowercase(), runId, start)
        return delivered
    }

    suspend fun recoverInterrupted(owner: SubagentOwner): Int {
        val snapshot = runtime.snapshot(owner.task.taskId) ?: return 0
        val generation = snapshot.ownership.generation
        if (generation < owner.task.generation || (generation == owner.task.generation && !snapshot.state.terminal)) return 0
        val start = trace.start()
        return store.recoverInterrupted(owner, clock.now()).also {
            trace.record(owner, snapshot.correlationId, "recover", if (it > 0) "reclassified" else "unchanged", null, start)
        }
    }

    private suspend fun canRead(owner: SubagentOwner): Boolean =
        runtime.snapshot(owner.task.taskId)?.ownership?.generation?.let { it >= owner.task.generation } == true

    private suspend fun admit(
        context: RuntimeTaskContext,
        parent: SubagentParent,
        batch: List<SubagentRequest>,
        started: Long,
    ): List<SubagentAdmission> = try {
        currentCoroutineContext().ensureActive()
        if (!fence.isCurrent(context, parent)) throw SubagentRejected(SubagentDenial.PARENT)
        currentCoroutineContext().ensureActive()
        store.admit(parent, batch, clock.now()).also { rows ->
            rows.forEach { trace.record(parent, "admit", if (it.inserted) "pending" else "replay", it.run.runId, started) }
        }
    } catch (denied: SubagentRejected) {
        trace.record(parent, "admit", denied.reason.name.lowercase(), started = started)
        throw denied
    }

    private suspend fun executeBatch(
        context: RuntimeTaskContext,
        parent: SubagentParent,
        newWork: List<Pair<SubagentAdmission, SubagentRequest>>,
    ) = supervisorScope {
        val failures = newWork.map { (admission, request) ->
            async {
                try {
                    permits.withPermit { execution.run(context, parent, admission, request) }
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    trace.record(parent, "execute", "storage_failed", admission.run.runId)
                    failure
                }
            }
        }.awaitAll()
        failures.firstOrNull { it != null }?.let { throw it }
    }
}
