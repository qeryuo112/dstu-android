package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.terminal.api.TerminalCell
import com.deepstudent.features.terminal.api.TerminalCommandException
import com.deepstudent.features.terminal.api.TerminalScreen
import com.deepstudent.features.terminal.api.TerminalSessionId
import com.deepstudent.features.terminal.api.TerminalSessionSnapshot
import com.deepstudent.features.terminal.api.TerminalTextFlags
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

internal class MainTerminalSessionTurnSource(
    private val upstream: MainChatTurnSource,
    private val uid: Int,
    private val terminal: MainAgentTerminalPort,
    private val logger: Logger,
) : MainChatTurnSource {
    override suspend fun capture(plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures {
        val base = upstream.capture(plan, slot)
        if (!plan.activeDeviceConversation()) return base
        val chat = plan.request.sessionId
        val resource = "terminal.${Digests.sha256HexUtf8(chat)}"
        val binding = ToolBinding(ToolTarget.APP, uid, resource, TERMINAL_DURATION_MILLIS, SCREEN_OUTPUT_BYTES)
        val tools = TerminalTool.entries.map { tool ->
            MainScopedChatTool(tool.descriptor, binding, { input -> tool.review(uid, input) }) { run ->
                run.requireDeviceTurn(plan, slot)
                ToolHandler { input -> execute(run.taskContext.taskId, chat, tool, input.deviceArgument(tool.argument)) }
            }
        }
        return MainChatTurnFeatures(base.projectInstructions, base.additionalReferences, base.scopedTools + tools)
    }

    private suspend fun execute(task: TaskId, chat: String, tool: TerminalTool, value: String): ToolHandlerResult {
        val started = System.nanoTime()
        var result = ToolDispatchCodes.EXECUTION_FAILED
        var id: TerminalSessionId? = null
        try {
            val reply = when (tool) {
                TerminalTool.OPEN -> opened(terminal.open(chat, value))
                TerminalTool.SCREEN -> terminal.screen(chat, TerminalSessionId(value))?.let { screen(TerminalSessionId(value), it) }
                TerminalTool.CLOSE -> TerminalSessionId(value).takeIf { terminal.close(chat, it) }?.let(::closed)
            }
            if (reply == null) {
                result = ToolDispatchCodes.TARGET_UNAVAILABLE
                return ToolHandlerResult.Failure(result)
            }
            id = reply.id
            result = reply.status
            return ToolHandlerResult.Success(reply.output)
        } catch (cancelled: CancellationException) {
            result = "CANCELLED"
            throw cancelled
        } catch (_: TerminalCommandException) {
            result = ToolDispatchCodes.TARGET_UNAVAILABLE
            return ToolHandlerResult.Failure(result)
        } catch (_: IllegalStateException) {
            result = ToolDispatchCodes.TARGET_UNAVAILABLE
            return ToolHandlerResult.Failure(result)
        } finally {
            traceDeviceTool(logger, task, ToolTarget.APP, tool.action, result, started, id?.value)
        }
    }
}

private enum class TerminalTool(val action: String, val argument: String, limit: Int, description: String, access: ToolAccess) {
    OPEN("open", "session_name", 40, "Open a named App terminal session for this conversation.", ToolAccess.WRITE),
    SCREEN("screen", "session_id", 64, "Read the visible screen and status of this conversation's Agent-owned terminal.", ToolAccess.READ),
    CLOSE("close", "session_id", 64, "Close this conversation's Agent-owned terminal session.", ToolAccess.WRITE),
    ;

    val descriptor = ToolDescriptor(
        name = "builtin-terminal_session_$action",
        owner = "builtin",
        version = 1,
        description = description,
        input = ToolSchema.requiredTextObject(mapOf(argument to 1..limit)) { _, value -> TERMINAL_TOKEN.matches(value) },
        policy = ToolPolicy(
            "terminal.session.$action",
            setOf(ToolTarget.APP),
            access,
            if (access == ToolAccess.WRITE) ToolSensitivity.HIGH else ToolSensitivity.MEDIUM,
            ToolProvenance.EXTERNAL,
        ),
    )

    fun review(uid: Int, input: JsonValue): String {
        val value = input.deviceArgument(argument)
        val operation = when (this) {
            OPEN -> "打开名称为 $value 的终端会话"
            SCREEN -> "读取终端会话 $value 的可视屏幕"
            CLOSE -> "关闭终端会话 $value"
        }
        return "APP（UID $uid）：$operation"
    }
}

private data class TerminalToolReply(val id: TerminalSessionId, val status: String, val output: JsonValue.Object)

private fun opened(id: TerminalSessionId) = terminalStatus(id, "opened")

private fun closed(id: TerminalSessionId) = terminalStatus(id, "closed")

private fun terminalStatus(id: TerminalSessionId, status: String) = TerminalToolReply(
    id,
    status,
    JsonValue.Object.Builder().put("sessionId", id.value).put("status", status).build(),
)

private fun screen(id: TerminalSessionId, snapshot: TerminalSessionSnapshot): TerminalToolReply {
    val visible = snapshot.screen.boundedVisibleText()
    val output = JsonValue.Object.Builder()
        .put("sessionId", id.value)
        .put("phase", snapshot.phase.name)
        .put("exitCode", snapshot.exitCode?.let { JsonValue.integer(it.toLong()) } ?: JsonValue.Null)
        .put("failure", snapshot.failure?.let { JsonValue.text(it.name) } ?: JsonValue.Null)
        .put("text", visible.text)
        .put("truncated", visible.truncated)
        .build()
    return TerminalToolReply(id, snapshot.phase.name, output)
}

private data class BoundedTerminalText(val text: String, val truncated: Boolean)

private fun TerminalScreen.boundedVisibleText(): BoundedTerminalText {
    val visible = lines.takeLast(size.rows)
    var truncated = visible.size > SCREEN_ROWS
    val text = StringBuilder()
    for ((index, row) in visible.take(SCREEN_ROWS).withIndex()) {
        if (index > 0) {
            if (text.length == SCREEN_CHARS) return BoundedTerminalText(text.toString(), true)
            text.append('\n')
        }
        if (row.size > SCREEN_COLUMNS) truncated = true
        for (cell in row.take(SCREEN_COLUMNS)) {
            val glyph = cell.visibleGlyph()
            if (text.length + glyph.length > SCREEN_CHARS) return BoundedTerminalText(text.toString(), true)
            text.append(glyph)
        }
    }
    return BoundedTerminalText(text.toString(), truncated)
}

private fun TerminalCell.visibleGlyph() = when {
    continuation -> ""
    style.flags and TerminalTextFlags.HIDDEN != 0 -> " "
    else -> text
}

private val TERMINAL_TOKEN = Regex("[A-Za-z0-9._-]+")
private const val TERMINAL_DURATION_MILLIS = 15_000L
private const val SCREEN_ROWS = 24
private const val SCREEN_COLUMNS = 96
private const val SCREEN_CHARS = 2_048
private const val SCREEN_OUTPUT_BYTES = 16_384
