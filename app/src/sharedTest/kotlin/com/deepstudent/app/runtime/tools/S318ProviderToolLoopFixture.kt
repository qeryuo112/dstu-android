package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.application.tools.ToolLoopOutcome
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderTool
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTurnState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class S318ProviderToolTurn(
    val selection: ProviderSelection,
    val sessionId: String,
    val messageId: String,
    val history: List<ProviderMessage>,
    val allowedNames: Set<String>,
)

/** The isolated replay fixtures keep their synthetic catalogs and explicit caller. */
internal suspend fun S318ProviderToolLoop.run(
    input: S318ProviderToolTurn,
    caller: ToolCaller,
    broker: CapabilityBroker,
    context: RuntimeTaskContext,
): ToolLoopOutcome {
    currentCoroutineContext().ensureActive()
    if (context.cancelRequested) throw CancellationException("task cancellation requested")
    val tools = if (!input.selection.runtime.capabilities.tools) {
        emptyList()
    } else {
        catalog.snapshot().filter { it.name in input.allowedNames && it.input.json["type"] == JsonValue.text("object") }
            .map { ProviderTool(it.name, it.description, it.input.json.literal()) }
    }
    val turn = PreparedProviderToolTurn(input.selection, input.sessionId, input.messageId, input.history, tools)
    return run(turn, ToolSession(caller, S317CapabilityGate(broker, context), ToolTurnState()), context)
}
