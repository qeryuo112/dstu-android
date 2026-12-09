package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.terminal.MainAgentTerminalSessions
import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationRunScope
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.environments.api.EnvironmentPackagePlans
import com.deepstudent.features.terminal.api.TerminalSessionId
import com.deepstudent.features.terminal.api.TerminalSessionSnapshot
import com.deepstudent.services.tools.api.ToolTarget

internal class MainAgentDevicePorts(
    val ownerUid: Int,
    val terminal: MainAgentTerminalPort,
    val packagePlans: suspend () -> EnvironmentPackagePlans?,
) {
    fun appendTo(upstream: MainChatTurnSource, logger: Logger): MainChatTurnSource =
        MainEnvironmentTurnSource(MainTerminalSessionTurnSource(upstream, ownerUid, terminal, logger), this, logger)
}

internal class MainAgentTerminalPort(private val acquire: suspend () -> MainAgentTerminalSessions) {
    suspend fun open(chat: String, name: String): TerminalSessionId = acquire().openForAgent(chat, name)

    suspend fun screen(chat: String, id: TerminalSessionId): TerminalSessionSnapshot? = acquire().screenForAgent(chat, id)

    suspend fun close(chat: String, id: TerminalSessionId): Boolean = acquire().closeForAgent(chat, id)
}

internal fun ChatGenerationPlan.activeDeviceConversation(): Boolean {
    val session = history?.turn?.conversation?.session ?: return true
    return session.id == request.sessionId && session.persistStatus == "active" && session.storage.deletedAt == null
}

internal fun ChatGenerationRunScope.requireDeviceTurn(plan: ChatGenerationPlan, slot: ChatGenerationSlot) {
    check(taskContext.taskId == plan.attempt.taskId && taskContext.generation == plan.attempt.generation && variantId == slot.id) {
        "device tool does not belong to this turn"
    }
}

internal fun JsonValue.deviceArgument(name: String): String = ((this as JsonValue.Object)[name] as JsonValue.Text).value

internal fun traceDeviceTool(
    logger: Logger,
    taskId: TaskId,
    target: ToolTarget,
    phase: String,
    result: String,
    started: Long,
    operationId: String? = null,
) {
    try {
        val fields = JsonValue.Object.Builder()
            .put("category", target.name)
            .put("phase", phase)
            .put("result", result)
            .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
            .build()
        val event = if (target == ToolTarget.APP) "tools.terminal" else "tools.environment"
        logger.log(LogRecord(LogLevel.INFO, event, taskId, operationId?.let(CorrelationId::parse), fields))
    } catch (_: Exception) {
        // Diagnostics cannot replace a tool result or cancellation.
    }
}
