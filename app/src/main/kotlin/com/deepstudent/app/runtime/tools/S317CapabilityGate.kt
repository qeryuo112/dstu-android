package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.services.runtime.api.CapabilityBinding
import com.deepstudent.services.runtime.api.CapabilityBlock
import com.deepstudent.services.runtime.api.CapabilityBudget
import com.deepstudent.services.runtime.api.CapabilityOutcome
import com.deepstudent.services.runtime.api.RuntimeRecordKey
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.tools.api.ToolApproval
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolExecutionGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The only approval bridge between the tool dispatcher and the real capability broker. All
 * variants of the same task generation share the lane; the broker remains the sole decision maker.
 */
internal class S317CapabilityGate(
    private val broker: CapabilityBroker,
    private val context: RuntimeTaskContext,
    private val approvalLane: Mutex = Mutex(),
    private val logger: Logger = NoopLogger,
) : ToolExecutionGate {
    override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult {
        val started = System.nanoTime()
        var result = "FAILED"
        try {
            return approvalLane.withLock {
                requireLive()
                when (val outcome = broker.execute(context, operation(approval), binding(approval), review(approval)) { run() }) {
                    is CapabilityOutcome.Performed -> outcome.result.also { result = "AUTHORIZED" }

                    is CapabilityOutcome.Blocked -> {
                        result = outcome.reason.name
                        blocked(outcome.reason)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            result = "CANCELLED"
            throw cancelled
        } finally {
            if (approval.reviewText != null) traceDecision(approval, result, started)
        }
    }

    private fun traceDecision(approval: ToolApproval, result: String, started: Long) {
        val fields = JsonValue.Object.Builder()
            .put("target", approval.binding.target.name)
            .put("uid", approval.binding.uid)
            .put("phase", "approval")
            .put("result", result)
            .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
            .build()
        try {
            logger.log(LogRecord(LogLevel.INFO, "tools.scoped.approval", taskId = context.taskId, fields = fields))
        } catch (_: Exception) {
            // Diagnostics cannot change the decision or suppress cancellation.
        }
    }

    /** Fenced pre-check: the current coroutine, durable cancellation, and the real lease. */
    private suspend fun requireLive() {
        currentCoroutineContext().ensureActive()
        if (context.cancelRequested) throw CancellationException("task cancellation requested")
        context.renewLease()
    }

    private suspend fun blocked(reason: CapabilityBlock): ToolDispatchResult {
        // The broker already cleared the ticket for these reasons; resume the tool loop without
        // recording `authorized`. An execution timeout already left the task RUNNING.
        if (reason != CapabilityBlock.EXECUTION_TIMEOUT) restoreRunning()
        return ToolDispatchResult.Failure(reason.name)
    }

    private suspend fun restoreRunning() {
        if (currentCoroutineContext().isActive && !context.cancelRequested) {
            context.transition(RuntimeState.RUNNING)
        }
    }

    private fun binding(approval: ToolApproval): CapabilityBinding = CapabilityBinding(
        caller = callerKey(approval.caller),
        target = RuntimeRecordKey.parse(approval.binding.target.name),
        uid = approval.binding.uid,
        resource = approval.binding.resourceKey?.let { RuntimeRecordKey.parse(it) } ?: NO_RESOURCE,
        fingerprint = approval.fingerprint,
        budget = CapabilityBudget(approval.binding.durationMillis, approval.binding.outputBytes),
    )

    /** Domain-separated digest: never truncates, and cannot collide with a shorter raw principal. */
    private fun callerKey(caller: ToolCaller): RuntimeRecordKey {
        val digest = Digests.sha256HexUtf8("caller\u0000${caller.origin.name}\u0000${caller.principal}")
        return RuntimeRecordKey.parse("caller.${caller.origin.name.lowercase()}.$digest")
    }

    private fun operation(approval: ToolApproval): RuntimeRecordKey {
        val digest = Digests.sha256HexUtf8(operationMaterial(approval).canonical())
        val category = if (approval.externalReapproval) "tools.external_reapproval" else "tools.invoke"
        return RuntimeRecordKey.parse("$category.$digest")
    }

    /** Derived from trusted descriptor metadata and machine binding only; never arguments. */
    private fun operationMaterial(approval: ToolApproval): JsonValue {
        val policy = approval.descriptor.policy
        return JsonValue.obj(
            "descriptor" to JsonValue.obj(
                "name" to JsonValue.text(approval.descriptor.name),
                "owner" to JsonValue.text(approval.descriptor.owner),
                "version" to JsonValue.integer(approval.descriptor.version.toLong()),
                "capability" to JsonValue.text(policy.capability),
                "sensitivity" to JsonValue.text(policy.sensitivity.name),
                "access" to JsonValue.text(policy.access.name),
                "provenance" to JsonValue.text(policy.provenance.name),
            ),
            "binding" to JsonValue.obj(
                "target" to JsonValue.text(approval.binding.target.name),
                "uid" to JsonValue.integer(approval.binding.uid.toLong()),
                "resource" to (approval.binding.resourceKey?.let { JsonValue.text(it) } ?: JsonValue.Null),
                "durationMillis" to JsonValue.integer(approval.binding.durationMillis),
                "outputBytes" to JsonValue.integer(approval.binding.outputBytes.toLong()),
            ),
        )
    }

    private fun review(approval: ToolApproval): String {
        val base = "tool ${approval.descriptor.name} for ${approval.binding.target.name}"
        val heading = if (approval.externalReapproval) "$base (external data re-approval)" else base
        return approval.reviewText?.let { "$heading\n\n$it" } ?: heading
    }

    private companion object {
        val NO_RESOURCE: RuntimeRecordKey = RuntimeRecordKey.parse("tool.none")
    }
}
