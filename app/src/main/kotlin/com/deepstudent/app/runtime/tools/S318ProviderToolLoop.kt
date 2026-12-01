package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.chat.backend.application.tools.ToolArtifactSink
import com.deepstudent.features.chat.backend.application.tools.ToolLoop
import com.deepstudent.features.chat.backend.application.tools.ToolLoopLimits
import com.deepstudent.features.chat.backend.application.tools.ToolLoopModel
import com.deepstudent.features.chat.backend.application.tools.ToolLoopOutcome
import com.deepstudent.features.chat.backend.application.tools.ToolLoopRoundHooks
import com.deepstudent.features.chat.backend.application.tools.ToolLoopTurn
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderCancellation
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderTool
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.tools.api.ToolCatalog
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** The host freezes the route and advertised tools before running the ordered loop. */
internal class PreparedProviderToolTurn(
    selection: ProviderSelection,
    val sessionId: String,
    val messageId: String,
    val history: List<ProviderMessage>,
    val tools: List<ProviderTool>,
) {
    val selection = selection.copy(
        vendor = selection.vendor.copy(headers = selection.vendor.headers.toList()),
        runtime = selection.runtime.copy(
            parameters = selection.runtime.parameters.copy(
                extraBody = selection.runtime.parameters.extraBody.toMap(),
                typedExtraBody = selection.runtime.parameters.typedExtraBody.toMap(),
            ),
        ),
    )

    init {
        require(sessionId.isNotBlank()) { "invalid provider session id" }
        require(messageId.isNotBlank()) { "invalid provider message id" }
    }
}

/** One loop per chat runtime, sharing the ordered scheduler across its variants and turns. */
internal class S318ProviderToolLoop(
    private val config: ProviderConfigService,
    private val access: ProviderCallAccess,
    val catalog: ToolCatalog,
    dispatch: ToolDispatchPort,
    artifacts: ToolArtifactSink,
    limits: ToolLoopLimits = ToolLoopLimits(),
    logger: Logger = NoopLogger,
) {
    private val loop = ToolLoop(dispatch, artifacts, limits, logger)

    fun advertisedTools(selection: ProviderSelection): List<ProviderTool> {
        if (!selection.runtime.capabilities.tools) return emptyList()
        val add = catalog.lookup(S316BuiltinToolCatalog.ADD) ?: return emptyList()
        if (add.policy.targets != setOf(ToolTarget.APP) || add.policy.capability != "script.pure") return emptyList()
        if (add.input.json["type"] != JsonValue.text("object")) return emptyList()
        return listOf(ProviderTool(add.name, add.description, add.input.json.literal()))
    }

    suspend fun run(
        input: PreparedProviderToolTurn,
        session: ToolSession,
        context: RuntimeTaskContext,
        hooks: ToolLoopRoundHooks? = null,
        decorate: (ToolLoopModel) -> ToolLoopModel = { it },
    ): ToolLoopOutcome {
        val job = currentCoroutineContext().job
        job.ensureActive()
        if (context.cancelRequested) throw CancellationException("task cancellation requested")
        val cancellation = ProviderCancellation { !job.isActive || context.cancelRequested }
        val turn = ToolLoopTurn(
            session = session,
            messageId = input.messageId,
            generation = context.generation,
            advertisedNames = input.tools.mapTo(LinkedHashSet()) { it.name },
            taskId = context.taskId,
        )
        val model = ToolLoopModel { history, events ->
            config.call(
                input.selection,
                history,
                tools = input.tools,
                sessionId = input.sessionId,
                cancellation = cancellation,
                access = access,
                events = events,
            )
        }
        return loop.run(turn, decorate(model), input.history, hooks)
    }
}
