package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.api.ScriptToolPort
import com.deepstudent.services.script.api.ScriptToolResult
import com.deepstudent.services.script.backend.canonicalToolName
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.api.ToolSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Synchronous PTC tool bridge. Every call crosses the real dispatcher under the script turn's
 * session. The dispatcher, gate and broker run on [Dispatchers.IO] inside the blocking worker call,
 * so a `Future.cancel(true)` that interrupts the `dstu-script-tool` thread cannot land inside a
 * SQLite lock wait; the script worker only waits for the result. Cancellation still propagates
 * through the blocking coroutine and the invocation owner to the IO work.
 */
internal class S317ScriptToolPort(
    private val dispatcher: ToolDispatchPort,
    private val session: ToolSession,
    private val invocationOwner: Job,
) : ScriptToolPort {
    private val sequence = AtomicInteger()

    override fun call(tool: String, arguments: JsonValue): ScriptToolResult {
        val name = canonicalToolName(tool)
            ?: return ScriptToolResult.Failure(UNKNOWN_TOOL, "tool is not registered")
        return try {
            runBlocking(invocationOwner) {
                withContext(Dispatchers.IO) { dispatch(name, arguments) }
            }
        } catch (_: CancellationException) {
            ScriptToolResult.Fatal(ScriptFailureKind.CANCELLED, CANCELLED_MESSAGE)
        } catch (_: InterruptedException) {
            ScriptToolResult.Fatal(ScriptFailureKind.CANCELLED, CANCELLED_MESSAGE)
        } catch (_: Exception) {
            ScriptToolResult.Failure(TOOL_FAILED, "tool call failed")
        }
    }

    /** Cancels and joins the invocation owner so approval settlement is durable before a receipt. */
    suspend fun settle() {
        withContext(NonCancellable) { invocationOwner.cancelAndJoin() }
    }

    private suspend fun dispatch(name: String, arguments: JsonValue): ScriptToolResult {
        currentCoroutineContext().ensureActive()
        val invocation = ToolInvocation("ptc.${sequence.incrementAndGet()}", name, arguments)
        return when (val preparation = dispatcher.prepare(session, invocation)) {
            is ToolPreparation.Rejected -> ScriptToolResult.Failure(preparation.code, "tool call rejected")

            is ToolPreparation.Ready -> when (val result = dispatcher.execute(preparation.call)) {
                is ToolDispatchResult.Success -> ScriptToolResult.Success(result.output)
                is ToolDispatchResult.Failure -> ScriptToolResult.Failure(result.code, "tool call failed")
            }
        }
    }

    private companion object {
        const val UNKNOWN_TOOL = "UNKNOWN_TOOL"
        const val TOOL_FAILED = "TOOL_FAILED"
        const val CANCELLED_MESSAGE = "script cancelled"
    }
}
