package com.deepstudent.features.workflow.backend.execution

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowCallResult
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowLogic
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowNodeObserver
import com.deepstudent.features.workflow.api.WorkflowNodePorts
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowRunInput
import com.deepstudent.features.workflow.api.WorkflowRunResult
import com.deepstudent.features.workflow.api.WorkflowRunStatus
import com.deepstudent.features.workflow.api.WorkflowValue
import com.deepstudent.features.workflow.backend.CompiledWorkflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Collections

class WorkflowExecutor {
    suspend fun run(
        graph: CompiledWorkflow,
        input: WorkflowRunInput,
        ports: WorkflowNodePorts,
        observer: WorkflowNodeObserver = WorkflowNodeObserver { _, _ -> },
    ): WorkflowRunResult {
        val ordered = graph.orderedFor(input.kind, input.triggerId)
        if (ordered.isEmpty()) {
            return WorkflowRunResult(WorkflowRunStatus.FAILED, emptyMap(), WorkflowCodes.TRIGGER_UNAVAILABLE)
        }
        val states = LinkedHashMap<String, WorkflowNodeState>()
        for (node in ordered) {
            currentCoroutineContext().ensureActive()
            executeNode(graph, node, input, ports, observer, states, currentCoroutineContext())
        }
        val anyUnhandledFailure = states.any { (nodeId, state) ->
            state is WorkflowNodeState.Failed && !isHandledFailure(graph, states, nodeId)
        }
        val status = if (anyUnhandledFailure) WorkflowRunStatus.FAILED else WorkflowRunStatus.SUCCESS
        val view = Collections.unmodifiableMap(LinkedHashMap(states))
        return WorkflowRunResult(status, view)
    }

    private suspend fun executeNode(
        graph: CompiledWorkflow,
        node: WorkflowNode,
        input: WorkflowRunInput,
        ports: WorkflowNodePorts,
        observer: WorkflowNodeObserver,
        states: MutableMap<String, WorkflowNodeState>,
        context: kotlin.coroutines.CoroutineContext,
    ) {
        when (val action = node.action) {
            is WorkflowAction.Trigger -> {
                val state = WorkflowNodeState.Succeeded(input.payload)
                states[node.id] = state
                observer.onState(node.id, state)
            }

            else -> {
                val active = try {
                    isControlActive(graph, node, states, context)
                } catch (failure: WorkflowValueException) {
                    val state = WorkflowNodeState.Failed(failure.code)
                    states[node.id] = state
                    observer.onState(node.id, state)
                    return
                }
                if (!active) {
                    skip(node, observer, states)
                    return
                }
                when (action) {
                    is WorkflowAction.Tool -> executeTool(node, action, ports, observer, states)
                    else -> evaluate(graph, node, action, ports, observer, states, context)
                }
            }
        }
    }

    private suspend fun evaluate(
        graph: CompiledWorkflow,
        node: WorkflowNode,
        action: WorkflowAction,
        ports: WorkflowNodePorts,
        observer: WorkflowNodeObserver,
        states: MutableMap<String, WorkflowNodeState>,
        context: kotlin.coroutines.CoroutineContext,
    ) {
        observer.onState(node.id, WorkflowNodeState.Running)
        val state = try {
            val value = when (action) {
                is WorkflowAction.Condition -> JsonValue.Bool(
                    WorkflowValues.compare(
                        WorkflowValues.resolve(action.left, states),
                        action.operator,
                        WorkflowValues.resolve(action.right, states),
                    ),
                )

                is WorkflowAction.Logic -> JsonValue.Bool(evaluateLogic(graph, node, action.operator, states))

                is WorkflowAction.Extract -> WorkflowExtractions.evaluate(action.operation, states, context)

                is WorkflowAction.Agent -> invokeAgent(node, action, ports, states)

                else -> throw WorkflowValueException(WorkflowCodes.NODE_FAILED)
            }
            WorkflowNodeState.Succeeded(value)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: WorkflowValueException) {
            WorkflowNodeState.Failed(failure.code)
        } catch (failure: Exception) {
            WorkflowNodeState.Failed(WorkflowCodes.NODE_FAILED)
        }
        states[node.id] = state
        observer.onState(node.id, state)
    }

    private fun evaluateLogic(
        graph: CompiledWorkflow,
        node: WorkflowNode,
        operator: WorkflowLogic,
        states: Map<String, WorkflowNodeState>,
    ): Boolean {
        val inputs = graph.incomingEdges[node.id].orEmpty().mapNotNull { edge ->
            val succeeded = states[edge.from] as? WorkflowNodeState.Succeeded ?: return@mapNotNull null
            WorkflowValues.boolean(succeeded.value)
        }
        return when (operator) {
            WorkflowLogic.AND -> inputs.isNotEmpty() && inputs.all { it }
            WorkflowLogic.OR -> inputs.any { it }
        }
    }

    private suspend fun invokeAgent(
        node: WorkflowNode,
        action: WorkflowAction.Agent,
        ports: WorkflowNodePorts,
        states: Map<String, WorkflowNodeState>,
    ): JsonValue {
        val prompt = (WorkflowValues.resolve(action.prompt, states) as? JsonValue.Text)?.value
            ?: throw WorkflowValueException(WorkflowCodes.NODE_FAILED)
        if (prompt.isEmpty() || prompt.codePointCount(0, prompt.length) > MAX_AGENT_PROMPT_CODE_POINTS) {
            throw WorkflowValueException(WorkflowCodes.NODE_FAILED)
        }
        val result = try {
            ports.invokeAgent(node.id, prompt)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            WorkflowCallResult.Failure(WorkflowCodes.NODE_FAILED)
        }
        currentCoroutineContext().ensureActive()
        return when (result) {
            is WorkflowCallResult.Success -> result.value
            is WorkflowCallResult.Failure -> throw WorkflowValueException(validCode(result.code))
        }
    }

    private suspend fun executeTool(
        node: WorkflowNode,
        action: WorkflowAction.Tool,
        ports: WorkflowNodePorts,
        observer: WorkflowNodeObserver,
        states: MutableMap<String, WorkflowNodeState>,
    ) {
        observer.onState(node.id, WorkflowNodeState.Running)
        val arguments = resolveArguments(action.arguments, states)
        val state = if (arguments == null) {
            WorkflowNodeState.Failed(WorkflowCodes.INPUT_UNAVAILABLE)
        } else {
            val result = try {
                ports.invokeTool(node.id, action.name, arguments)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                WorkflowCallResult.Failure(WorkflowCodes.NODE_FAILED)
            }
            currentCoroutineContext().ensureActive()
            when (result) {
                is WorkflowCallResult.Success -> WorkflowNodeState.Succeeded(result.value)
                is WorkflowCallResult.Failure -> WorkflowNodeState.Failed(validCode(result.code))
            }
        }
        states[node.id] = state
        observer.onState(node.id, state)
    }

    private fun isControlActive(
        graph: CompiledWorkflow,
        node: WorkflowNode,
        states: Map<String, WorkflowNodeState>,
        context: kotlin.coroutines.CoroutineContext,
    ): Boolean {
        val incoming = graph.incomingEdges[node.id].orEmpty()
        if (incoming.isEmpty()) return true
        return incoming.any { edge ->
            val sourceAction = graph.orderedNodes.firstOrNull { it.id == edge.from }?.action
            WorkflowBranchRules.activates(edge, sourceAction, states[edge.from], context)
        }
    }

    private suspend fun skip(node: WorkflowNode, observer: WorkflowNodeObserver, states: MutableMap<String, WorkflowNodeState>) {
        states[node.id] = WorkflowNodeState.Skipped
        observer.onState(node.id, WorkflowNodeState.Skipped)
    }

    private fun isHandledFailure(graph: CompiledWorkflow, states: Map<String, WorkflowNodeState>, failedNodeId: String): Boolean =
        graph.incomingEdges.any { (targetId, edges) ->
            states[targetId] is WorkflowNodeState.Succeeded &&
                edges.any { it.from == failedNodeId && it.rule == WorkflowEdgeRule.OnError }
        }

    private fun resolveArguments(arguments: Map<String, WorkflowValue>, states: Map<String, WorkflowNodeState>): JsonValue.Object? {
        val resolved = LinkedHashMap<String, JsonValue>()
        for ((key, value) in arguments) {
            val resolvedValue = try {
                WorkflowValues.resolve(value, states)
            } catch (failure: WorkflowValueException) {
                return null
            }
            resolved[key] = resolvedValue
        }
        return JsonValue.Object.from(resolved)
    }

    private fun validCode(code: String): String = if (CODE_PATTERN.matches(code)) code else WorkflowCodes.NODE_FAILED

    private companion object {
        const val MAX_AGENT_PROMPT_CODE_POINTS = 4000
        val CODE_PATTERN = Regex("[A-Z0-9_]{1,64}")
    }
}
