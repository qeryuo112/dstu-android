package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.execution.RoutedShell
import com.deepstudent.app.execution.ShellRouter
import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.services.execution.api.ShellBudget
import com.deepstudent.services.execution.api.ShellCommand
import com.deepstudent.services.execution.api.ShellReceipt
import com.deepstudent.services.execution.api.ShellResult
import com.deepstudent.services.execution.api.ShellScope
import com.deepstudent.services.execution.api.ShellTarget
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolDispatchCodes
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class MainShellTurnSource(private val upstream: MainChatTurnSource, private val router: ShellRouter, private val logger: Logger) :
    MainChatTurnSource {
    override suspend fun capture(plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures {
        val base = upstream.capture(plan, slot)
        val sessionId = plan.request.sessionId
        val history = plan.history?.turn?.conversation?.session
        if (history != null &&
            (history.id != sessionId || history.persistStatus != "active" || history.storage.deletedAt != null)
        ) {
            return base
        }
        val shellTools = AgentShellTool.entries.mapNotNull { tool ->
            val probe = router.capture(ShellCommand(tool.shellTarget, ":")) ?: return@mapNotNull null
            CapturedAgentShell(router, probe.scope, probe.authorizationVersion, logger).scopedTool(tool, plan, slot)
        }
        return MainChatTurnFeatures(base.projectInstructions, base.additionalReferences, base.scopedTools + shellTools)
    }
}

private enum class AgentShellTool(val shellTarget: ShellTarget, val toolTarget: ToolTarget, name: String, description: String) {
    LINUX(ShellTarget.LINUX, ToolTarget.LINUX, "builtin-linux_execute", "Run a command in the prepared Linux environment with approval."),
    SHIZUKU(
        ShellTarget.SHIZUKU,
        ToolTarget.SHIZUKU,
        "builtin-shizuku_execute",
        "Run a command using the prepared Shizuku identity with approval.",
    ),
    ;

    val descriptor = ToolDescriptor(
        name = name,
        owner = "builtin",
        version = 1,
        description = description,
        input = ToolSchema.requiredTextObject(mapOf(COMMAND to 1..ShellCommand.MAX_TEXT_BYTES)) { _, text ->
            try {
                ShellCommand(shellTarget, text)
                true
            } catch (_: IllegalArgumentException) {
                false
            }
        },
        policy = ToolPolicy("shell.execute", setOf(toolTarget), ToolAccess.WRITE, ToolSensitivity.HIGH, ToolProvenance.EXTERNAL),
    )
}

private class CapturedAgentShell(
    private val router: ShellRouter,
    private val scope: ShellScope,
    private val authorizationVersion: String,
    private val logger: Logger,
) {
    fun scopedTool(tool: AgentShellTool, plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainScopedChatTool {
        val binding = ToolBinding(
            tool.toolTarget,
            scope.uid,
            resourceKey(plan.request.sessionId),
            ShellBudget.DURATION_MILLIS,
            OUTPUT_BYTES,
        )
        return MainScopedChatTool(tool.descriptor, binding, ::review) { runScope ->
            val task = runScope.taskContext
            check(task.taskId == plan.attempt.taskId && task.generation == plan.attempt.generation && runScope.variantId == slot.id) {
                "shell descriptor does not belong to this turn"
            }
            ToolHandler { execute(task.taskId, command(it)) }
        }
    }

    private fun resourceKey(sessionId: String): String {
        val identity = JsonValue.array(
            listOf(
                sessionId,
                scope.target.name,
                scope.uid.toString(),
                scope.resource,
                scope.directory,
                scope.ownerUid?.toString().orEmpty(),
                authorizationVersion,
            ).map(JsonValue::text),
        )
        return "shell.${Digests.sha256HexUtf8(identity.canonical())}"
    }

    private fun review(input: JsonValue): String = buildString {
        appendLine("执行身份：${scope.target.name}，UID ${scope.uid}${scope.ownerUid?.let { "（Android owner UID $it）" }.orEmpty()}")
        appendLine("起始目录：${scope.directory}（不是沙箱）")
        appendLine()
        append(command(input))
    }

    private suspend fun execute(taskId: TaskId, text: String): ToolHandlerResult {
        val started = System.nanoTime()
        var result = "CANCELLED"
        try {
            val prepared = router.capture(ShellCommand(scope.target, text))
            if (prepared == null) {
                result = ToolDispatchCodes.TARGET_UNAVAILABLE
                return ToolHandlerResult.Failure(result)
            }
            if (prepared.scope != scope || prepared.authorizationVersion != authorizationVersion) {
                result = ToolDispatchCodes.BINDING_CHANGED
                return ToolHandlerResult.Failure(result)
            }
            currentCoroutineContext().ensureActive()
            val outcome = prepared.executeAuthorized(taskId.value)
            currentCoroutineContext().ensureActive()
            result = outcome.code()
            return if (outcome is ShellResult.Exited) {
                ToolHandlerResult.Success(
                    receipt(outcome.receipt),
                )
            } else {
                ToolHandlerResult.Failure(result)
            }
        } finally {
            trace(taskId, result, started)
        }
    }

    private fun receipt(receipt: ShellReceipt) = JsonValue.Object.Builder()
        .put("target", scope.target.name)
        .put("expectedUid", scope.uid)
        .put("observedUid", receipt.observedUid)
        .put("ownerUid", scope.ownerUid?.let { JsonValue.integer(it.toLong()) } ?: JsonValue.Null)
        .put("exitCode", receipt.exitCode)
        .put("status", if (receipt.exitCode == 0) "exited_zero" else "exited_nonzero")
        .put("durationMillis", receipt.durationMillis)
        .put("stdout", receipt.output.stdout)
        .put("stderr", receipt.output.stderr)
        .put("stdoutTruncated", receipt.output.stdoutTruncated)
        .put("stderrTruncated", receipt.output.stderrTruncated)
        .build()

    private fun trace(taskId: TaskId, result: String, started: Long) {
        val fields = JsonValue.Object.Builder()
            .put("target", scope.target.name)
            .put("uid", scope.uid)
            .put("phase", "execute")
            .put("result", result)
            .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
            .build()
        try {
            logger.log(LogRecord(LogLevel.INFO, "tools.shell", taskId = taskId, fields = fields))
        } catch (_: Exception) {
            // A diagnostic failure cannot mask cancellation or change the result.
        }
    }
}

private suspend fun ShellRouter.capture(command: ShellCommand): RoutedShell? = try {
    prepare(command)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
} catch (_: LinkageError) {
    null
}

private fun ShellResult.code(): String = when (this) {
    is ShellResult.Exited -> if (receipt.exitCode == 0) "EXIT_ZERO" else "EXIT_NONZERO"
    is ShellResult.Unavailable -> code.name
    is ShellResult.Blocked -> "BLOCKED"
}

private fun command(input: JsonValue): String = ((input as JsonValue.Object)[COMMAND] as JsonValue.Text).value

private const val COMMAND = "command"

// Each captured byte can expand to a six-byte JSON escape; keep space for the metadata and envelope.
private const val OUTPUT_BYTES = 6 * ShellBudget.TOTAL_BYTES + 4096
