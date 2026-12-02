package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.script.MinimalScriptTools
import com.deepstudent.app.runtime.script.ScriptRuntimeHandler
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.MonotonicClock
import com.deepstudent.core.common.time.SystemMonotonicClock
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.script.api.ScriptEngine
import com.deepstudent.services.script.backend.PtcScriptHandler
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptReceiptStore
import com.deepstudent.services.script.backend.ScriptToolPolicy
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTurnState
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

/**
 * Runs one PTC script task from a real parent runtime handler. The script body stays on the parent
 * coroutine; a dedicated child job owns only this turn's tool invocations so its cancellation and
 * the script wall deadline remain separate boundaries.
 */
internal class S317ScriptRuntimeHandler(
    private val engine: ScriptEngine,
    private val receipts: ScriptReceiptStore,
    private val dispatcher: ToolDispatchPort,
    private val broker: CapabilityBroker,
    private val monotonicClock: MonotonicClock = SystemMonotonicClock,
    private val logger: Logger = NoopLogger,
    private val scriptPolicy: ScriptToolPolicy = MinimalScriptTools.policy,
) : RuntimeTaskHandler {
    override suspend fun execute(context: RuntimeTaskContext, payload: JsonValue) = coroutineScope {
        val invocationOwner = SupervisorJob(currentCoroutineContext().job)
        val session = ToolSession(
            ToolCaller(ToolOrigin.SCRIPT, callerPrincipal(context)),
            S317CapabilityGate(broker, context),
            ToolTurnState(),
        )
        val port = S317ScriptToolPort(dispatcher, session, invocationOwner)
        val scripts = ScriptRuntimeHandler(
            PtcScriptHandler(
                engine,
                scriptPolicy,
                port,
                CommitDelegate(receipts, port),
                logger,
                monotonicClock = monotonicClock,
            ),
        )
        try {
            scripts.execute(context, payload)
        } finally {
            port.settle()
        }
    }

    private fun callerPrincipal(context: RuntimeTaskContext): String =
        "ptc." + Digests.sha256HexUtf8("${context.taskId.value}\u0000${context.generation}")

    private class CommitDelegate(private val delegate: ScriptReceiptStore, private val port: S317ScriptToolPort) :
        ScriptReceiptStore by delegate {
        override suspend fun commit(receipt: ScriptReceipt) {
            port.settle()
            delegate.commit(receipt)
        }
    }
}
