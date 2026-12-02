package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.script.runtimeState
import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.api.RuntimeTaskQuery
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.script.api.ScriptEngine
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.api.ScriptLimits
import com.deepstudent.services.script.backend.S321PtcRequest
import com.deepstudent.services.script.backend.ScriptFailureRecord
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptReceiptContent
import com.deepstudent.services.script.backend.ScriptTerminalState
import com.deepstudent.services.script.backend.receiptFactId
import com.deepstudent.services.script.data.SqlS321PtcReceiptStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Instant

/** Trusted App caller only. The outer tool gate must already have admitted this call. */
internal class MainPtcChildTasks(
    private val controller: RuntimeController,
    private val receipts: SqlS321PtcReceiptStore,
    private val clock: WallClock = SystemWallClock,
    private val logger: Logger = NoopLogger,
) {
    suspend fun run(parent: RuntimeTaskContext, key: String, arguments: JsonValue.Object, limits: ScriptLimits): ScriptReceipt {
        val started = System.nanoTime()
        val caller = currentCoroutineContext().job
        val submission = bind(parent, key, arguments, limits)
        var child: RuntimeTaskGeneration? = null
        var cancellation: CancellationException? = null
        try {
            caller.ensureActive()
            withContext(NonCancellable) {
                val handle = controller.submit(submission)
                val snapshot = checkNotNull(controller.snapshot(handle.taskId)) { "PTC_CHILD_IDENTITY_MISSING" }
                child = RuntimeTaskGeneration(handle.taskId, snapshot.ownership.generation)
            }
            caller.ensureActive()
            val target = checkNotNull(child)
            logChild(logger, target, "submitted", started, parent.taskId)
            val receipt = readSettled(awaitChild(target, RuntimeSnapshot::settled))
            caller.ensureActive()
            logChild(logger, target, receipt.state.name.lowercase(), started, parent.taskId)
            return receipt
        } catch (cancelled: CancellationException) {
            cancellation = cancelled
            throw cancelled
        } finally {
            val target = child
            if (target != null && cancellation != null) {
                withContext(NonCancellable) { settleCancellation(target, parent.taskId, started, cancellation) }
            }
        }
    }

    suspend fun readPage(receipt: ScriptReceipt, handle: JsonValue.Object, offset: Long, limit: Int): JsonValue.Object? {
        if (receipt.state != ScriptTerminalState.COMPLETED) return null
        val envelope = receipt.result as? JsonValue.Object ?: return null
        if (envelope["object_handle"] != handle || receipts.findReceipt(receipt.taskId, receipt.generation) != receipt) return null
        return receipts.readPage(receipt.taskId, receipt.generation, handle, offset, limit)
    }

    private suspend fun bind(parent: RuntimeTaskContext, key: String, arguments: JsonValue.Object, limits: ScriptLimits): TaskSubmission {
        currentCoroutineContext().ensureActive()
        if (parent.cancelRequested) throw CancellationException("PTC parent cancelled")
        val snapshot = checkNotNull(controller.snapshot(parent.taskId)) { "PTC_PARENT_STALE" }
        val captured = MainPtcChildSubmission.Parent.capture(snapshot)
        check(parent.generation == captured.task.generation && captured.owns(snapshot, clock.now())) { "PTC_PARENT_STALE" }
        if (snapshot.execution.cancelRequested) throw CancellationException("PTC parent cancelled")
        parent.renewLease()
        S321PtcRequest.parse(arguments, limits)
        require(key.isNotBlank()) { "missing PTC call identity" }
        val payload = MainPtcChildSubmission(captured, arguments, limits)
        val dedupeKey = "ptc.chat." + Digests.sha256HexUtf8("${parent.taskId.value}\u0000${parent.generation}\u0000$key")
        return TaskSubmission(KIND, payload.encode(), snapshot.correlationId, dedupeKey)
    }

    private suspend fun awaitChild(child: RuntimeTaskGeneration, accept: (RuntimeSnapshot) -> Boolean): RuntimeSnapshot =
        withTimeout(SETTLEMENT_MILLIS) {
            var snapshot = childSnapshot(child)
            while (!accept(snapshot)) {
                check(snapshot.ownership.leaseUntil?.isAfter(clock.now()) != false) { "PTC_CHILD_LEASE_EXPIRED" }
                delay(POLL_MILLIS)
                snapshot = childSnapshot(child)
            }
            snapshot
        }

    private suspend fun childSnapshot(child: RuntimeTaskGeneration): RuntimeSnapshot {
        val snapshot = checkNotNull(controller.snapshot(child.taskId)) { "PTC_CHILD_IDENTITY_MISSING" }
        check(snapshot.kind == KIND && snapshot.ownership.generation == child.generation) { "PTC_CHILD_IDENTITY_CHANGED" }
        return snapshot
    }

    private suspend fun readSettled(snapshot: RuntimeSnapshot): ScriptReceipt {
        val receipt = checkNotNull(receipts.findReceipt(snapshot.taskId, snapshot.ownership.generation)) { "PTC_CHILD_RECEIPT_MISSING" }
        check(
            receipt.state.runtimeState() == snapshot.state && receipt.factId == snapshot.execution.businessFactId &&
                receipt.receipt == snapshot.execution.receipt,
        ) { "PTC_CHILD_RECEIPT_MISMATCH" }
        return receipt
    }

    private suspend fun settleCancellation(
        child: RuntimeTaskGeneration,
        parent: TaskId,
        started: Long,
        cancellation: CancellationException,
    ) {
        try {
            // TaskSupervisor can skip an already-cancelled handler. Wait until it can own its receipt before cancelling it.
            val admitted = awaitChild(child) { it.settled() || it.execution.checkpoint != null }
            if (!admitted.settled()) {
                val result = controller.cancelIfGeneration(child.taskId, child.generation)
                check(result is RuntimeCancelResult.Requested || result is RuntimeCancelResult.AlreadyTerminal) {
                    "PTC_CHILD_CANCEL_REJECTED"
                }
            }
            val receipt = readSettled(awaitChild(child, RuntimeSnapshot::settled))
            logChild(logger, child, "cancel_settled_${receipt.state.name.lowercase()}", started, parent)
        } catch (failure: Exception) {
            logChild(logger, child, "cancel_settlement_unavailable", started, parent, LogLevel.WARN)
            if (failure !== cancellation) cancellation.addSuppressed(failure)
        }
    }

    companion object {
        val KIND = TaskKind.parse("script.ptc_chat")
        private const val POLL_MILLIS = 50L
        private val SETTLEMENT_MILLIS = ScriptLimits.MAX_WALL_TIME.plusSeconds(30).toMillis()
    }
}

internal class MainPtcChildHandler(
    private val parentTasks: () -> RuntimeTaskQuery,
    private val receipts: SqlS321PtcReceiptStore,
    private val tools: MainRuntimeTools,
    private val engine: ScriptEngine,
    private val clock: WallClock = SystemWallClock,
    private val logger: Logger = NoopLogger,
) : RuntimeTaskHandler {
    override suspend fun execute(context: RuntimeTaskContext, payload: JsonValue) {
        val started = System.nanoTime()
        val caller = currentCoroutineContext().job
        try {
            if (prior(context) != null) return
            context.checkpoint(JsonValue.Object.Builder().put("stage", "ptc_child_admitted").build())
            val submission = runCatching { MainPtcChildSubmission.decode(payload) }.getOrNull()
            if (submission == null) {
                reject(context, started, ScriptFailureKind.INVALID_REQUEST, "PTC_CHILD_PAYLOAD_INVALID")
                return
            }
            if (!checkParent(context, submission.parent, started)) return
            caller.ensureActive()
            S321PtcRun(engine, receipts, tools.dispatcher, tools.catalog, tools.broker, submission.limits, logger)
                .execute(context, submission.arguments)
        } catch (failure: Exception) {
            if (failure is CancellationException || context.cancelRequested || !caller.isActive) {
                withContext(NonCancellable) {
                    if (prior(context) == null) reject(context, started, ScriptFailureKind.CANCELLED, "PTC_CHILD_CANCELLED")
                }
            }
            throw failure
        }
    }

    private suspend fun checkParent(context: RuntimeTaskContext, parent: MainPtcChildSubmission.Parent, started: Long): Boolean {
        val snapshot = parentTasks().snapshot(parent.task.taskId)
        if (parent.owns(snapshot, clock.now()) && parent.task.taskId != context.taskId) {
            if (snapshot?.execution?.cancelRequested == true) throw CancellationException("PTC parent cancelled")
            return true
        }
        reject(context, started, ScriptFailureKind.POLICY_VIOLATION, "PTC_PARENT_STALE")
        return false
    }

    private suspend fun prior(context: RuntimeTaskContext) = receipts.findReceipt(context.taskId, context.generation)

    private fun reject(context: RuntimeTaskContext, started: Long, kind: ScriptFailureKind, code: String) {
        val state = if (kind == ScriptFailureKind.CANCELLED) ScriptTerminalState.CANCELLED else ScriptTerminalState.FAILED
        val receipt = ScriptReceipt(
            receiptFactId(context.taskId, context.generation),
            context.taskId,
            context.generation,
            state,
            "ptc:${state.name.lowercase()}:0:" + Digests.sha256HexUtf8(code).take(16),
            clock.now(),
            ScriptReceiptContent(null, emptyList(), ScriptFailureRecord(kind, code), 0, 0),
        )
        val stored = receipts.commit(receipt, ScriptLimits.DEFAULT_MAX_RESULT_BYTES) { context.cancelRequested }
        logChild(logger, RuntimeTaskGeneration(context.taskId, context.generation), code, started, level = LogLevel.WARN)
        if (stored.state == ScriptTerminalState.CANCELLED && state != ScriptTerminalState.CANCELLED) {
            throw CancellationException("PTC child cancelled")
        }
    }
}

private fun MainPtcChildSubmission.Parent.owns(snapshot: RuntimeSnapshot?, now: Instant): Boolean = snapshot != null &&
    snapshot.taskId == task.taskId && snapshot.state == RuntimeState.RUNNING && !snapshot.execution.confirmationRequired &&
    snapshot.ownership.generation == task.generation && snapshot.ownership.ownerId == ownerId &&
    snapshot.ownership.ownerEpoch == ownerEpoch && snapshot.ownership.leaseUntil?.isAfter(now) == true

private fun RuntimeSnapshot.settled(): Boolean = state.terminal && ownership.ownerId == null && ownership.leaseUntil == null

private fun logChild(
    logger: Logger,
    child: RuntimeTaskGeneration,
    phase: String,
    started: Long,
    parent: TaskId? = null,
    level: LogLevel = LogLevel.INFO,
) {
    val fields = JsonValue.Object.Builder()
        .put("owner", "app.runtime.tools")
        .put("generation", child.generation)
        .put("phase", phase)
        .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
        .build()
    val correlation = parent?.let { CorrelationId.parse(it.value) }
    runCatching { logger.log(LogRecord(level, "s321.ptc.child", child.taskId, correlation, fields)) }
}
