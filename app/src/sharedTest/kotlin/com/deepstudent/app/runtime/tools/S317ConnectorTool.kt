package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.ConnectorConfirm
import com.deepstudent.features.chat.api.ConnectorOperation
import com.deepstudent.features.chat.api.ConnectorOperationDraft
import com.deepstudent.features.chat.api.ConnectorOperationLedger
import com.deepstudent.features.chat.api.ConnectorOperationState
import com.deepstudent.features.chat.api.ConnectorOutcome
import com.deepstudent.features.chat.api.ConnectorResolution
import com.deepstudent.features.chat.api.ConnectorSubmitClaim
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.backend.ToolDispatcher
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * The isolated host's synthetic connector submission tool over the real connector ledger. The host
 * fixes the audited draft, binding and caller; arguments must name exactly that operation. No
 * provider exists: the injected effect is the only "external" side effect, and it observes the
 * durable ledger through an independent reader before it runs.
 */
internal class S317ConnectorTool(
    private val ledger: ConnectorOperationLedger,
    private val spec: ConnectorOperationDraft,
    private val binding: ToolBinding,
    private val effect: suspend (ConnectorOperation, String) -> ConnectorOutcome.Committed,
    private val clock: WallClock = SystemWallClock,
) {
    val caller: ToolCaller = ToolCaller(ToolOrigin.CHAT, "connector." + Digests.sha256HexUtf8(spec.sessionId))

    private val descriptor = ToolDescriptor(
        name = NAME,
        owner = OWNER,
        version = 1,
        description = "synthetic local connector submission",
        input = ToolSchema.unrestricted(),
        policy = ToolPolicy(
            capability = "connector.synthetic",
            targets = setOf(ToolTarget.APP),
            access = ToolAccess.WRITE,
            sensitivity = ToolSensitivity.HIGH,
            provenance = ToolProvenance.LOCAL,
        ),
    )

    val dispatcher: ToolDispatchPort = ToolDispatcher(
        ToolRegistry().apply { register(descriptor, handler()) },
        ToolBindingResolver { resolvedCaller, resolvedDescriptor, arguments ->
            if (resolvedCaller == caller && resolvedDescriptor == descriptor && matches(arguments)) binding else null
        },
    )

    private fun matches(arguments: JsonValue): Boolean {
        val objectValue = arguments as? JsonValue.Object ?: return false
        if (objectValue.keys().any { it !in ALLOWED_ARGUMENT_KEYS }) return false
        val operationId = (objectValue["operation_id"] as? JsonValue.Text)?.value ?: return false
        val previewSha256 = (objectValue["preview_sha256"] as? JsonValue.Text)?.value ?: return false
        if (operationId != spec.operationId || previewSha256 != spec.preview.sha256) return false
        val idempotencyKey = objectValue["idempotency_key"] ?: return true
        return idempotencyKey is JsonValue.Text
    }

    private fun handler(): ToolHandler = ToolHandler { arguments ->
        when (val result = run(arguments)) {
            is ToolDispatchResult.Success -> ToolHandlerResult.Success(result.output)
            is ToolDispatchResult.Failure -> ToolHandlerResult.Failure(result.code)
        }
    }

    private suspend fun run(arguments: JsonValue): ToolDispatchResult {
        if (!matches(arguments)) return ToolDispatchResult.Failure("TARGET_UNAVAILABLE")
        val operation = ledger.read(spec.sessionId, spec.operationId)
            ?: return ToolDispatchResult.Failure("NOT_FOUND")
        bindingFailure(operation)?.let { return ToolDispatchResult.Failure(it) }
        previewFailure(operation)?.let { return ToolDispatchResult.Failure(it) }
        if (operation.state == ConnectorOperationState.DRAFT) {
            when (val result = ledger.confirm(spec.sessionId, spec.operationId, spec.preview.sha256, clock.now())) {
                is ConnectorConfirm.Confirmed -> Unit
                is ConnectorConfirm.Rejected -> return ToolDispatchResult.Failure(result.reason.name)
            }
        }
        return submit()
    }

    private suspend fun submit(): ToolDispatchResult {
        val claim = ledger.beginSubmit(
            spec.sessionId,
            spec.operationId,
            spec.destination.capabilityFingerprint,
            spec.preview.sha256,
            clock.now(),
        )
        return when (claim) {
            is ConnectorSubmitClaim.Claimed -> perform(claim.operation)
            is ConnectorSubmitClaim.AlreadyCommitted -> receipt(claim.operation, replay = true)
            is ConnectorSubmitClaim.Rejected -> ToolDispatchResult.Failure(claim.reason.name)
        }
    }

    private suspend fun perform(operation: ConnectorOperation): ToolDispatchResult = try {
        currentCoroutineContext().ensureActive()
        val committed = effect(operation, spec.preview.serialized)
        currentCoroutineContext().ensureActive()
        when (val resolved = ledger.resolve(spec.sessionId, spec.operationId, committed, clock.now())) {
            is ConnectorResolution.Applied -> receipt(resolved.operation, replay = false)
            is ConnectorResolution.Rejected -> ToolDispatchResult.Failure(resolved.reason.name)
        }
    } catch (cancelled: CancellationException) {
        settleUnknown(cancelled)
        throw cancelled
    } catch (_: Exception) {
        if (settleUnknown()) {
            ToolDispatchResult.Failure("OUTCOME_UNKNOWN")
        } else {
            ToolDispatchResult.Failure("CONNECTOR_SETTLEMENT_UNAVAILABLE")
        }
    }

    private suspend fun settleUnknown(cancelled: CancellationException? = null): Boolean = withContext(NonCancellable) {
        try {
            ledger.markUnknown(spec.sessionId, spec.operationId, UNKNOWN_NOTE) is ConnectorResolution.Applied
        } catch (failure: Exception) {
            if (cancelled != null && failure !== cancelled) cancelled.addSuppressed(failure)
            false
        }
    }

    private fun receipt(operation: ConnectorOperation, replay: Boolean): ToolDispatchResult {
        val evidence = operation.payload.evidence
            ?: return ToolDispatchResult.Failure("CONNECTOR_EVIDENCE_MISSING")
        val external = operation.payload.externalOperationId?.let { JsonValue.text(it) } ?: JsonValue.Null
        return ToolDispatchResult.Success(
            JsonValue.obj(
                "operation_id" to JsonValue.text(operation.operationId),
                "state" to JsonValue.text("committed"),
                "external_operation_id" to external,
                "evidence" to evidence,
                "idempotent_replay" to JsonValue.bool(replay),
            ),
            false,
        )
    }

    private fun bindingFailure(operation: ConnectorOperation): String? =
        if (operation.destination == spec.destination) null else "BINDING_MISMATCH"

    private fun previewFailure(operation: ConnectorOperation): String? = if (operation.payload.previewSha256 == spec.preview.sha256 &&
        operation.payload.preview?.serialized == spec.preview.serialized
    ) {
        null
    } else {
        "PREVIEW_MISMATCH"
    }

    companion object {
        const val NAME = "s317_connector_submit"
        const val OWNER = "chat"
        private const val UNKNOWN_NOTE = "submission_outcome_unknown"
        private val ALLOWED_ARGUMENT_KEYS = setOf("operation_id", "preview_sha256", "idempotency_key")
    }
}
