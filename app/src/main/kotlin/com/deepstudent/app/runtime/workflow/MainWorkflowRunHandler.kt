package com.deepstudent.app.runtime.workflow

import com.deepstudent.app.runtime.automation.WorkflowAgentInvoker
import com.deepstudent.app.runtime.automation.WorkflowAgentTurn
import com.deepstudent.app.runtime.tools.MainRuntimeTools
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowCallResult
import com.deepstudent.features.workflow.api.WorkflowNodeObserver
import com.deepstudent.features.workflow.api.WorkflowNodePorts
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowRunInput
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowRunStatus
import com.deepstudent.features.workflow.backend.WorkflowCompilation
import com.deepstudent.features.workflow.backend.WorkflowGraphCompiler
import com.deepstudent.features.workflow.backend.execution.WorkflowExecutor
import com.deepstudent.features.workflow.data.runs.SqlWorkflowRuns
import com.deepstudent.features.workflow.data.runs.WorkflowClaim
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.tools.api.ToolDispatchCodes
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.backend.ToolDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Executes one persisted workflow run on the real runtime task. Tool calls go through the
 * process-owned dispatcher, the chat capability gate, and the real capability broker.
 */
internal class MainWorkflowRunHandler(
    private val runs: SqlWorkflowRuns,
    private val tools: MainRuntimeTools,
    private val agent: WorkflowAgentInvoker? = null,
    private val executor: WorkflowExecutor = WorkflowExecutor(),
) : RuntimeTaskHandler {
    override suspend fun execute(context: RuntimeTaskContext, payload: JsonValue) {
        val runId = ((payload as? JsonValue.Object)?.get("runId") as? JsonValue.Text)?.value
            ?: throw IllegalStateException("workflow run payload is invalid")
        val taskId = context.taskId.value
        val generation = context.generation
        val row = when (val claim = runs.claimForExecution(runId, taskId, generation)) {
            is WorkflowClaim.CancelledBeforeBind, is WorkflowClaim.NotOwned -> return
            is WorkflowClaim.Claimed -> claim.row
        }
        val compiled = compile(row)
        if (compiled == null) {
            runs.finish(runId, taskId, generation, success = false, code = WORKFLOW_GRAPH_UNAVAILABLE)
            return
        }
        val observer = WorkflowNodeObserver { nodeId, state ->
            runs.updateNode(runId, taskId, generation, nodeId, state)
            if (state is WorkflowNodeState.Running) runs.updatePhase(runId, taskId, generation, WorkflowRunPhase.RUNNING)
        }
        try {
            val result = executor.run(
                compiled,
                WorkflowRunInput(row.trigger.kind, row.trigger.id, JsonValue.Object.EMPTY),
                DispatcherPorts(row.identity.workflowId, runId, context, tools.chatTurn(context), runs, agent),
                observer,
            )
            runs.finish(runId, taskId, generation, result.status == WorkflowRunStatus.SUCCESS, result.code)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (context.cancelRequested) {
                    runs.finishCancelled(runId, taskId, generation)
                } else {
                    runs.finishInterrupted(runId, taskId, generation)
                }
            }
            throw cancelled
        }
    }

    private fun compile(
        row: com.deepstudent.features.workflow.data.runs.WorkflowRunRow,
    ): com.deepstudent.features.workflow.backend.CompiledWorkflow? {
        val graph = runCatching { runs.graphFor(row) }.getOrNull() ?: return null
        return (WorkflowGraphCompiler.compile(graph) as? WorkflowCompilation.Ready)?.workflow
    }

    private class DispatcherPorts(
        private val workflowId: String,
        private val runId: String,
        private val context: RuntimeTaskContext,
        private val turn: com.deepstudent.app.runtime.tools.MainToolTurn,
        private val runs: SqlWorkflowRuns,
        private val agent: WorkflowAgentInvoker?,
    ) : WorkflowNodePorts {
        override suspend fun invokeTool(nodeId: String, name: String, arguments: JsonValue.Object): WorkflowCallResult {
            if (name !in ALLOWED_TOOLS) return WorkflowCallResult.Failure(WORKFLOW_TOOL_NOT_ALLOWED)
            val callId = "wf." + Digests.sha256HexUtf8("$runId\u0000$nodeId").take(32)
            val prepared = turn.dispatcher.prepare(turn.chat, ToolInvocation(callId, name, arguments))
            if (prepared is ToolPreparation.Rejected) return WorkflowCallResult.Failure(prepared.code)
            if (prepared !is ToolPreparation.Ready) return WorkflowCallResult.Failure(ToolDispatchCodes.TARGET_UNAVAILABLE)
            runs.updatePhase(runId, context.taskId.value, context.generation, WorkflowRunPhase.WAITING_APPROVAL)
            val result = turn.dispatcher.execute(prepared.call)
            runs.updatePhase(runId, context.taskId.value, context.generation, WorkflowRunPhase.RUNNING)
            return when (result) {
                is ToolDispatchResult.Success -> WorkflowCallResult.Success(result.output)
                is ToolDispatchResult.Failure -> WorkflowCallResult.Failure(result.code)
            }
        }

        /** A graph agent turn reuses the production chat agent; an unbound process fails explicitly. */
        override suspend fun invokeAgent(nodeId: String, prompt: String): WorkflowCallResult {
            val invoker = agent ?: return WorkflowCallResult.Failure(WORKFLOW_AGENT_UNCONFIGURED)
            return invoker.invoke(
                WorkflowAgentTurn(workflowId = workflowId, runId = runId, nodeId = nodeId, prompt = prompt),
            )
        }
    }

    private companion object {
        const val WORKFLOW_TOOL_NOT_ALLOWED = "WORKFLOW_TOOL_NOT_ALLOWED"
        const val WORKFLOW_AGENT_UNCONFIGURED = "WORKFLOW_AGENT_UNCONFIGURED"
        const val WORKFLOW_GRAPH_UNAVAILABLE = "WORKFLOW_GRAPH_UNAVAILABLE"
        val ALLOWED_TOOLS = setOf("builtin-script_add", "builtin-script_echo")
    }
}

/** Business completion fact written by the same run transaction; runtime reconciles it. */
internal class WorkflowRunCompletionSource(private val runs: SqlWorkflowRuns) :
    com.deepstudent.services.runtime.api.BusinessCompletionSource {
    override suspend fun find(taskId: com.deepstudent.core.common.id.TaskId, generation: Long) =
        runs.findCompletion(taskId.value, generation)?.toBusinessCompletion()

    override suspend fun pending(consumerId: String, limit: Int) = runs.pendingCompletions(limit).map { it.toBusinessCompletion() }

    override suspend fun acknowledge(consumerId: String, factId: String) {
        runs.acknowledgeCompletion(consumerId, factId)
    }

    private fun com.deepstudent.features.workflow.data.runs.WorkflowCompletionRow.toBusinessCompletion() =
        com.deepstudent.services.runtime.api.BusinessCompletion(
            factId = factId,
            taskId = com.deepstudent.core.common.id.TaskId.parse(taskId),
            generation = generation,
            state = when (state) {
                WorkflowRunPhase.SUCCESS -> com.deepstudent.services.runtime.api.RuntimeState.COMPLETED
                WorkflowRunPhase.FAILED -> com.deepstudent.services.runtime.api.RuntimeState.FAILED
                else -> com.deepstudent.services.runtime.api.RuntimeState.CANCELLED
            },
            receipt = receipt,
            committedAt = java.time.Instant.ofEpochMilli(committedAtMs),
        )
}

/** Runtime task-kind bridge backed by the process controller; keeps the data module runtime-free. */
internal class WorkflowRuntimeTaskPort(
    private val submitTask: suspend (String) -> String,
    private val cancelTask: suspend (String, Long) -> Boolean,
) : com.deepstudent.features.workflow.data.runs.WorkflowRunTaskPort {
    override suspend fun enqueue(runId: String, workflowId: String): String = submitTask(runId)

    override suspend fun cancel(taskId: String, generation: Long): Boolean = cancelTask(taskId, generation)
}
