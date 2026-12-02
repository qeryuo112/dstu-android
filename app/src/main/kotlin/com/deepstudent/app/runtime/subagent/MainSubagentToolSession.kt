package com.deepstudent.app.runtime.subagent

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentQuota
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentTask
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.features.chat.backend.application.ChatGenerationRunScope
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentLinkedQueue

internal class MainSubagentToolSession(
    private val task: RuntimeTaskGeneration,
    private val variant: String,
    private val tokens: ULong,
    private val selected: MainSubagentEnablement,
    private val authority: MainSubagentAuthority,
    private val worker: ((MainSubagentModelUsage) -> Unit) -> SubagentWorker,
) {
    private var ordinal = 0

    fun handler(scope: ChatGenerationRunScope) = ToolHandler { arguments ->
        val description = MainSubagentTool.description(arguments)
        when {
            description == null -> ToolHandlerResult.Failure("ARGUMENTS_INVALID")
            !owns(scope) -> ToolHandlerResult.Failure("SUBAGENT_PARENT")
            else -> invoke(scope, description)
        }
    }

    private fun owns(scope: ChatGenerationRunScope): Boolean =
        scope.variantId == variant && scope.taskContext.taskId == task.taskId && scope.taskContext.generation == task.generation

    private suspend fun invoke(scope: ChatGenerationRunScope, description: String): ToolHandlerResult = try {
        val parent = authority.live(selected, scope.taskContext)
        when {
            parent == null -> ToolHandlerResult.Failure("SUBAGENT_PARENT")
            selected.binding.depth >= SubagentLimits.MAX_DEPTH -> ToolHandlerResult.Failure("SUBAGENT_DEPTH")
            tokens == 0uL -> ToolHandlerResult.Failure("CHAT_BUDGET_TOKENS")
            else -> run(scope, description, parent.correlationId)
        }
    } catch (failure: SubagentRejected) {
        ToolHandlerResult.Failure("SUBAGENT_${failure.reason.name}")
    } catch (failure: DstuException) {
        ToolHandlerResult.Failure(failure.error.code.takeIf { it in BUDGET_ERRORS } ?: "SUBAGENT_FAILED")
    }

    private suspend fun run(scope: ChatGenerationRunScope, description: String, correlation: CorrelationId?): ToolHandlerResult {
        val allowance = scope.reserveSubagentAllowance(tokens, WORKER_MILLIS)
        val binding = selected.binding
        val owner = SubagentOwner(binding.workspaceId, binding.sessionId, task)
        val parent = SubagentParent(owner, binding.depth, allowance.budget, allowance.deadline, correlation)
        val key = "call_" + Digests.sha256HexUtf8("$variant\u0000${++ordinal}")
        val request = SubagentRequest(key, SubagentTask.MODEL, description, SubagentQuota(allowance.tokens, 0, allowance.workerMillis))
        val observed = ConcurrentLinkedQueue<MainSubagentModelUsage>()
        val engine = authority.orchestrator(worker { observed.add(it) })
        val result = try {
            engine.run(scope.taskContext, parent, listOf(request)).single()
        } finally {
            for (usage in observed) {
                scope.observeSubagentUsage(usage.runId, usage.estimatedInputTokens, usage.estimatedOutputTokens, usage.reported)
            }
        }
        val envelope = result.envelope ?: return ToolHandlerResult.Failure("SUBAGENT_RESULT_NOT_READY")
        if (authority.live(selected, scope.taskContext) == null) throw CancellationException("parent no longer owns subagent delivery")
        currentCoroutineContext().ensureActive()
        return when (engine.deliver(owner, result.run.runId)) {
            SubagentDelivery.DELIVERED, SubagentDelivery.ALREADY_DELIVERED -> ToolHandlerResult.Success(envelope)
            else -> ToolHandlerResult.Failure("SUBAGENT_DELIVERY_REJECTED")
        }
    }

    private companion object {
        const val WORKER_MILLIS = 60_000L
        val BUDGET_ERRORS = setOf(
            "CHAT_BUDGET_REQUIRED",
            "CHAT_BUDGET_USAGE_MISSING",
            "CHAT_BUDGET_ROUNDS",
            "CHAT_BUDGET_TIME",
            "CHAT_BUDGET_TOKENS",
            "CHAT_BUDGET_COST",
            "CHAT_BUDGET_UNKNOWN_COST",
        )
    }
}
