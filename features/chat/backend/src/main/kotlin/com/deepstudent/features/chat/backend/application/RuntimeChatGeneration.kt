package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.ChatGenerationOperations
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatGenerationSnapshot
import com.deepstudent.features.chat.api.chatConflict
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeSnapshotObserver
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskCanceller
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import com.deepstudent.services.runtime.api.RuntimeTaskQuery
import com.deepstudent.services.runtime.api.TaskHandle
import com.deepstudent.services.runtime.api.TaskSubmitter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

class RuntimeChatGeneration(
    private val store: ChatGenerationStore,
    private val transport: ChatGenerationTransport,
    private val logger: Logger = NoopLogger,
    private val clock: WallClock = SystemWallClock,
    private val goalSubmissions: com.deepstudent.features.chat.backend.goal.ChatGoalSubmissions? = null,
) : RuntimeTaskHandler {
    private class Pending(
        val request: ChatGenerationRequest,
        val payload: JsonValue,
        val goal: com.deepstudent.features.chat.backend.goal.ChatGoalTurn?,
    ) {
        fun rejection(
            context: RuntimeTaskContext,
            status: com.deepstudent.features.chat.api.goal.ChatGoalStatus,
            at: java.time.Instant,
        ): com.deepstudent.features.chat.backend.goal.ChatGoalRejection? {
            val turn = goal?.takeIf { it.wake } ?: return null
            return com.deepstudent.features.chat.backend.goal.ChatGoalRejection(
                com.deepstudent.services.runtime.api.RuntimeTaskGeneration(context.taskId, context.generation),
                request.sessionId,
                turn,
                status,
                at,
            )
        }
    }

    private val submissions = ConcurrentHashMap<String, Pending>()
    private val submitLocks = Array(32) { Mutex() }
    private val lifecycle = ChatVariantLifecycle()

    fun operations(
        submitter: TaskSubmitter,
        observer: RuntimeSnapshotObserver,
        canceller: RuntimeTaskCanceller,
        query: RuntimeTaskQuery,
    ): ChatGenerationOperations = object : ChatGenerationOperations {
        override suspend fun submit(request: ChatGenerationRequest) =
            goalSubmissions?.submit(request) { goal -> enqueue(submitter, request, goal) } ?: enqueue(submitter, request)
        override fun observe(taskId: TaskId) =
            observer.observeSnapshots(taskId).filterNotNull().filter { it.kind == ChatGenerationTask.KIND }
                .map { ChatGenerationSnapshot(taskId, it.state, store.readback(taskId, it.ownership.generation)) }

        override suspend fun cancel(taskId: TaskId): RuntimeCancelResult {
            val task = query.snapshot(taskId)?.takeIf { it.kind == ChatGenerationTask.KIND } ?: return RuntimeCancelResult.NotFound(taskId)
            return canceller.cancelIfGeneration(taskId, task.ownership.generation)
        }

        override suspend fun cancelVariant(taskId: TaskId, sessionId: String, variantId: String) =
            lifecycle.cancel(ChatVariantAddress(taskId, sessionId, variantId))
    }

    override suspend fun execute(context: RuntimeTaskContext, payload: JsonValue) {
        val key = ChatGenerationTask.key(payload)
        val pending = submissions[key]?.takeIf { it.payload == payload } ?: throw RuntimeTaskInterruptedException()
        submissions.remove(key, pending)
        val request = pending.request
        var plan: ChatGenerationPlan? = null
        try {
            val captured = ChatGenerationPlanner.plan(
                store.source(request.sessionId),
                request,
                context.taskId,
                context.generation,
                clock.now(),
                pending.goal,
            )
            plan = captured
            val execution = ChatGenerationExecution(store, transport, clock, logger)
            val prepared = execution.prepare(captured)
            val effective = prepared.plan
            plan = effective
            runVariants(context, effective, prepared.slots, execution)
            currentCoroutineContext().ensureActive()
            val end = withContext(NonCancellable) { store.complete(effective, clock.now()) }
            if (end == RuntimeState.INTERRUPTED) throw RuntimeTaskInterruptedException()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { settleCancelled(context, pending, plan) }
            throw cancelled
        } catch (failure: Exception) {
            withContext(NonCancellable) { settleFailure(context, pending, failure) }
            throw failure
        }
    }

    private suspend fun runVariants(
        context: RuntimeTaskContext,
        plan: ChatGenerationPlan,
        prepared: List<PreparedGenerationSlot>,
        execution: ChatGenerationExecution,
    ) {
        val owned = prepared.map { item ->
            item to lifecycle.register(ChatVariantAddress(plan.attempt.taskId, plan.request.sessionId, item.slot.id))
        }
        try {
            val attachments = prepared.flatMap { it.call?.attachments.orEmpty() }.distinctBy { it.id }
            store.begin(plan, attachments)
            val change = java.util.concurrent.atomic.AtomicLong()
            val publish: suspend () -> Unit = {
                if (!context.cancelRequested) context.checkpoint(JsonValue.integer(change.incrementAndGet()))
            }
            publish()
            val approvalLane = Mutex()
            coroutineScope {
                for ((item, registration) in owned) {
                    launch {
                        registration.use {
                            it.execute { cancelled ->
                                val owner = ChatGenerationOwner(context, approvalLane, { cancelled() || context.cancelRequested }, publish)
                                execution.run(plan, item, owner)
                            }
                        }
                    }
                }
            }
        } finally {
            owned.forEach { it.second.close() }
        }
    }

    private suspend fun settleCancelled(context: RuntimeTaskContext, pending: Pending, plan: ChatGenerationPlan?) {
        val now = clock.now()
        if (!context.cancelRequested) {
            store.interrupt(context.taskId, context.generation, now)
        } else {
            pending.rejection(context, com.deepstudent.features.chat.api.goal.ChatGoalStatus.PAUSED, now)?.let {
                store.rejectGoalBeforeAdmission(it)
            }
            if (plan == null) {
                store.cancelBeforeAdmission(context.taskId, context.generation, pending.request.sessionId, now)
            } else {
                store.cancel(plan, now)
            }
        }
    }

    private suspend fun settleFailure(context: RuntimeTaskContext, pending: Pending, failure: Exception) {
        val now = clock.now()
        com.deepstudent.features.chat.backend.goal.ChatGoalFailures.beforeAdmission(failure)?.let { status ->
            pending.rejection(context, status, now)?.let { store.rejectGoalBeforeAdmission(it) }
        }
        store.interrupt(context.taskId, context.generation, now)
    }

    suspend fun submitGoal(
        submitter: TaskSubmitter,
        request: ChatGenerationRequest,
        goal: com.deepstudent.features.chat.backend.goal.ChatGoalTurn,
    ): TaskHandle = enqueue(submitter, request, goal)

    private suspend fun enqueue(
        submitter: TaskSubmitter,
        request: ChatGenerationRequest,
        goal: com.deepstudent.features.chat.backend.goal.ChatGoalTurn? = null,
    ): TaskHandle {
        val submission = ChatGenerationTask.submission(request)
        val key = checkNotNull(submission.dedupeKey)
        val lock = submitLocks[(key.hashCode() and Int.MAX_VALUE) % submitLocks.size]
        return withContext(NonCancellable) {
            lock.withLock {
                val entry = Pending(request, submission.payload, goal)
                val previous = submissions.putIfAbsent(key, entry)
                if (previous != null &&
                    previous.payload != entry.payload
                ) {
                    chatConflict("CHAT_REQUEST_CONFLICT", "chat request id was already used")
                }
                try {
                    submitter.submit(submission).also { if (it.deduplicated) submissions.remove(key, entry) }
                } catch (failure: Exception) {
                    submissions.remove(key, entry)
                    throw failure
                }
            }
        }
    }
}
