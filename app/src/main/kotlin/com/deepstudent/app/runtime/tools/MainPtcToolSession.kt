package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.backend.application.ChatGenerationRunScope
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.script.backend.S321PtcRequest
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptRequestException
import com.deepstudent.services.script.backend.ScriptTerminalState
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class MainPtcToolSession(
    private val parent: RuntimeTaskGeneration,
    private val variantId: String,
    private val tasks: MainPtcChildTasks,
    private val logger: Logger,
) {
    private val calls = AtomicInteger()
    private val objects = ConcurrentHashMap<JsonValue.Object, ScriptReceipt>()

    fun runHandler(scope: ChatGenerationRunScope): ToolHandler {
        requireOwner(scope)
        return ToolHandler { arguments -> observed("run") { run(scope, arguments as JsonValue.Object) } }
    }

    fun readHandler(scope: ChatGenerationRunScope): ToolHandler {
        requireOwner(scope)
        return ToolHandler { arguments -> observed("read") { read(arguments as JsonValue.Object) } }
    }

    private fun requireOwner(scope: ChatGenerationRunScope) {
        check(
            parent.taskId == scope.taskContext.taskId && parent.generation == scope.taskContext.generation && variantId == scope.variantId,
        ) {
            "PTC handler does not belong to this variant"
        }
    }

    private suspend fun run(scope: ChatGenerationRunScope, arguments: JsonValue.Object): ToolHandlerResult = try {
        val request = S321PtcRequest.parse(arguments)
        val limits = request.limits
        val allowed = scope.reservePtcAllowance(limits.maxToolCalls, minOf(limits.wallTime.toMillis(), MAX_SCRIPT_MILLIS))
        val key = "ptc:$variantId:${calls.incrementAndGet()}"
        publish(tasks.run(scope.taskContext, key, arguments, limits.copy(wallTime = Duration.ofMillis(allowed))))
    } catch (_: ScriptRequestException) {
        ToolHandlerResult.Failure("INVALID_PTC_REQUEST")
    } catch (failure: DstuException) {
        val code = failure.error.code.takeIf { it in budgetFailures } ?: "PTC_RUN_FAILED"
        ToolHandlerResult.Failure(code)
    }

    private fun publish(receipt: ScriptReceipt): ToolHandlerResult {
        if (receipt.state != ScriptTerminalState.COMPLETED) {
            return ToolHandlerResult.Failure(receipt.failure?.kind?.let { "PTC_${it.name}" } ?: "PTC_RUN_FAILED")
        }
        val envelope = receipt.result as? JsonValue.Object ?: return ToolHandlerResult.Failure("PTC_RESULT_INVALID")
        if (envelope["result_materialized"] != JsonValue.bool(true)) return ToolHandlerResult.Success(envelope)
        val handle = envelope["object_handle"] as? JsonValue.Object ?: return ToolHandlerResult.Failure("PTC_RESULT_INVALID")
        val size = envelope["result_bytes"] ?: return ToolHandlerResult.Failure("PTC_RESULT_INVALID")
        objects[handle] = receipt
        return ToolHandlerResult.Success(
            JsonValue.Object.Builder().put("result_materialized", true).put("object_handle", handle)
                .put("result_bytes", size).put("encoding", "utf-8").build(),
        )
    }

    private suspend fun read(arguments: JsonValue.Object): ToolHandlerResult {
        val request = MainPtcToolArguments.decodePage(arguments) ?: return ToolHandlerResult.Failure("ARGUMENTS_INVALID")
        val receipt = objects[request.handle] ?: return ToolHandlerResult.Failure("PTC_OBJECT_NOT_FOUND")
        return try {
            val page = readInlinePage(receipt, request) ?: return ToolHandlerResult.Failure("PTC_OBJECT_NOT_FOUND")
            ToolHandlerResult.Success(page)
        } catch (_: IllegalArgumentException) {
            ToolHandlerResult.Failure("PTC_PAGE_INVALID")
        }
    }

    private suspend fun readInlinePage(receipt: ScriptReceipt, request: MainPtcToolArguments.Page): JsonValue.Object? {
        val page = tasks.readPage(receipt, request.handle, request.offset, request.limit) ?: return null
        if (page.utf8Size() <= CHAT_INLINE_BYTES) return page
        val smaller = tasks.readPage(receipt, request.handle, request.offset, (request.limit / 2).coerceAtLeast(1)) ?: return null
        check(smaller.utf8Size() <= CHAT_INLINE_BYTES) { "PTC page exceeds the chat inline limit" }
        return smaller
    }

    private suspend fun observed(phase: String, action: suspend () -> ToolHandlerResult): ToolHandlerResult {
        val start = System.nanoTime()
        val result = action()
        val outcome = (result as? ToolHandlerResult.Failure)?.code ?: "ok"
        val fields = JsonValue.Object.Builder().put("owner", "app.runtime.tools").put("generation", parent.generation)
            .put("phase", phase).put("outcome", outcome)
            .put("duration_ms", ClockChecks.monotonicElapsedMillis(start, System.nanoTime()) ?: 0L).build()
        val level = if (result is ToolHandlerResult.Success) LogLevel.INFO else LogLevel.WARN
        runCatching { logger.log(LogRecord(level, "s321.ptc.chat", parent.taskId, fields = fields)) }
        return result
    }

    private companion object {
        const val MAX_SCRIPT_MILLIS = 295_000L
        const val CHAT_INLINE_BYTES = 2_048
        val budgetFailures = setOf("CHAT_BUDGET_TOOL_CALLS", "CHAT_BUDGET_TIME", "CHAT_BUDGET_REQUIRED")
    }
}
