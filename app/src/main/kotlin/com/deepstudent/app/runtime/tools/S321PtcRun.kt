package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.script.ScriptCompletionSource
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.script.api.ScriptEngine
import com.deepstudent.services.script.api.ScriptExecutionRequest
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.api.ScriptLimits
import com.deepstudent.services.script.backend.S321PtcRequest
import com.deepstudent.services.script.backend.ScriptAuthorization
import com.deepstudent.services.script.backend.ScriptFailureRecord
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptReceiptContent
import com.deepstudent.services.script.backend.ScriptReceiptStore
import com.deepstudent.services.script.backend.ScriptRequestException
import com.deepstudent.services.script.backend.ScriptTaskRequest
import com.deepstudent.services.script.backend.ScriptTerminalState
import com.deepstudent.services.script.backend.ScriptToolAuthorizer
import com.deepstudent.services.script.backend.ScriptToolPolicy
import com.deepstudent.services.script.backend.receiptFactId
import com.deepstudent.services.script.data.SqlS321PtcReceiptStore
import com.deepstudent.services.tools.api.PreparedToolCall
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCatalog
import com.deepstudent.services.tools.api.ToolDispatchCodes
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.backend.ToolDispatcher
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.time.Instant

internal class S321PtcRun(
    private val engine: ScriptEngine,
    private val receipts: SqlS321PtcReceiptStore,
    dispatcher: ToolDispatchPort,
    catalog: ToolCatalog,
    private val broker: CapabilityBroker,
    private val parentLimits: ScriptLimits? = null,
    private val logger: Logger = NoopLogger,
) : RuntimeTaskHandler {
    constructor(
        engine: ScriptEngine,
        receipts: SqlS321PtcReceiptStore,
        registry: ToolRegistry,
        resolver: ToolBindingResolver,
        broker: CapabilityBroker,
        parentLimits: ScriptLimits? = null,
        logger: Logger = NoopLogger,
    ) : this(engine, receipts, isolatedDispatcher(registry, resolver, logger), registry, broker, parentLimits, logger)

    val completionSource = ScriptCompletionSource(receipts)
    private val policy = ScriptToolPolicy.strict(pureTools.keys, ScriptToolAuthorizer { ScriptAuthorization.Allowed }) { name ->
        isRegisteredPure(catalog, name)
    }
    private val pureDispatcher = PureDispatcher(dispatcher, catalog)

    override suspend fun execute(context: RuntimeTaskContext, payload: JsonValue) {
        val job = currentCoroutineContext().job
        val cancelled = { context.cancelRequested || !job.isActive }
        val request = try {
            S321PtcRequest.parse(payload, parentLimits)
        } catch (error: ScriptRequestException) {
            withContext(NonCancellable) {
                throwIfCancelled(persist(invalidReceipt(context, error), ScriptLimits.DEFAULT_MAX_RESULT_BYTES, cancelled))
            }
            return
        }
        val attempt = AttemptStore(request.limits.maxResultBytes, cancelled)
        val handler = S317ScriptRuntimeHandler(
            BoundedEngine(engine, request.limits),
            attempt,
            pureDispatcher,
            broker,
            scriptPolicy = policy,
        )
        handler.execute(ReceiptContext(context, attempt), mappedPayload(request))
        throwIfCancelled(checkNotNull(attempt.durable))
    }

    private fun mappedPayload(request: ScriptTaskRequest) = JsonValue.Object.Builder()
        .put("script", request.source)
        .put("maxCalls", request.limits.maxToolCalls)
        .put("wallTimeMillis", request.limits.wallTime.toMillis())
        .build()

    private fun invalidReceipt(context: RuntimeTaskContext, error: ScriptRequestException): ScriptReceipt = ScriptReceipt(
        receiptFactId(context.taskId, context.generation),
        context.taskId,
        context.generation,
        ScriptTerminalState.FAILED,
        "ptc:failed:0:" + Digests.sha256HexUtf8(error.code).take(16),
        Instant.now(),
        ScriptReceiptContent(
            null,
            emptyList(),
            ScriptFailureRecord(ScriptFailureKind.INVALID_REQUEST, "${error.code}: ${error.message}"),
            0,
            0,
        ),
    )

    private fun persist(receipt: ScriptReceipt, maxBytes: Int, cancelled: () -> Boolean): ScriptReceipt {
        val durable = try {
            receipts.commit(receipt, maxBytes, cancelled)
        } catch (error: Exception) {
            log(receipt, "store_failed")
            throw error
        }
        log(durable, durable.state.name.lowercase())
        return durable
    }

    private fun throwIfCancelled(receipt: ScriptReceipt) {
        if (receipt.state == ScriptTerminalState.CANCELLED) throw CancellationException("script task cancelled")
    }

    private fun log(receipt: ScriptReceipt, outcome: String) {
        val fields = JsonValue.Object.Builder()
            .put("owner", "app.runtime.tools")
            .put("generation", receipt.generation)
            .put("receipt_id", receipt.factId)
            .put("outcome", outcome)
            .put("duration_ms", receipt.durationMillis)
            .put("calls_used", receipt.callsUsed)
            .apply { receipt.failure?.let { put("failure_kind", it.kind.name) } }
            .build()
        val level = if (outcome == "completed") LogLevel.INFO else LogLevel.WARN
        runCatching { logger.log(LogRecord(level, "s321.ptc.commit", receipt.taskId, fields = fields)) }
    }

    private inner class AttemptStore(private val maxBytes: Int, private val cancelled: () -> Boolean) : ScriptReceiptStore by receipts {
        var durable: ScriptReceipt? = null
            private set

        override suspend fun commit(receipt: ScriptReceipt) {
            durable = persist(receipt, maxBytes, cancelled)
        }
    }

    private class ReceiptContext(private val parent: RuntimeTaskContext, private val attempt: AttemptStore) : RuntimeTaskContext by parent {
        override suspend fun checkpoint(value: JsonValue?) {
            val fact = attempt.durable
            parent.checkpoint(if (fact != null) terminalCheckpoint(fact) else value)
        }

        private fun terminalCheckpoint(fact: ScriptReceipt) = JsonValue.Object.Builder()
            .put("stage", fact.state.name.lowercase())
            .put("callsUsed", fact.callsUsed)
            .build()
    }

    /** The S1 parser owns tool count and wall time; the remaining ceilings stay on the engine request. */
    private class BoundedEngine(private val engine: ScriptEngine, private val limits: ScriptLimits) : ScriptEngine {
        override fun execute(request: ScriptExecutionRequest) = engine.execute(request.copy(limits = limits))
    }

    private class PureDispatcher(private val delegate: ToolDispatchPort, private val catalog: ToolCatalog) : ToolDispatchPort {
        override fun prepare(session: ToolSession, invocation: ToolInvocation): ToolPreparation {
            if (!isRegisteredPure(catalog, invocation.name)) return ToolPreparation.Rejected(ToolDispatchCodes.TOOL_NOT_FOUND)
            val preparation = delegate.prepare(session, invocation)
            if (preparation is ToolPreparation.Ready && preparation.call.descriptor != pureTools[invocation.name]) {
                return ToolPreparation.Rejected(ToolDispatchCodes.STALE_ENTRY)
            }
            return preparation
        }

        override suspend fun execute(prepared: PreparedToolCall): ToolDispatchResult {
            val name = prepared.descriptor.name
            if (prepared.descriptor != pureTools[name] || !isRegisteredPure(catalog, name)) {
                return ToolDispatchResult.Failure(ToolDispatchCodes.STALE_ENTRY)
            }
            return delegate.execute(prepared)
        }
    }

    private companion object {
        val pureTools = S316BuiltinToolCatalog.descriptors().associateBy { it.name }

        fun isRegisteredPure(catalog: ToolCatalog, name: String): Boolean {
            val expected = pureTools[name] ?: return false
            return catalog.lookup(name) == expected
        }

        fun isolatedDispatcher(registry: ToolRegistry, resolver: ToolBindingResolver, logger: Logger) = ToolDispatcher(
            registry,
            ToolBindingResolver { caller, descriptor, arguments ->
                if (descriptor != pureTools[descriptor.name]) null else resolver.resolve(caller, descriptor, arguments)
            },
            logger,
        )
    }
}
