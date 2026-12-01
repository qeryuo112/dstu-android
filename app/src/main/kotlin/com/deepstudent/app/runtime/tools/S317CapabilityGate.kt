package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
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
 * The only approval bridge between the tool dispatcher and the real capability broker. Each parent
 * handler builds one gate for its own turn; the private mutex serializes tool calls on the same
 * task/generation. The broker remains the sole decision maker: this class only maps a prepared
 * [ToolApproval] to broker machine values and never approves on its own.
 */
internal class S317CapabilityGate(private val broker: CapabilityBroker, private val context: RuntimeTaskContext) : ToolExecutionGate {
    private val mutex = Mutex()

    override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult = mutex.withLock {
        requireLive()
        val outcome = broker.execute(context, operation(approval), binding(approval), review(approval)) { run() }
        when (outcome) {
            is CapabilityOutcome.Performed -> outcome.result
            is CapabilityOutcome.Blocked -> blocked(outcome.reason)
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
        return if (approval.externalReapproval) "$base (external data re-approval)" else base
    }

    private companion object {
        val NO_RESOURCE: RuntimeRecordKey = RuntimeRecordKey.parse("tool.none")
    }
}
