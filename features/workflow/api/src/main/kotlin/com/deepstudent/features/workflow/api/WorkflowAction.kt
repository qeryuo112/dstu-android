package com.deepstudent.features.workflow.api

import com.deepstudent.core.common.json.JsonValue

sealed interface WorkflowAction {
    data class Trigger(val kind: WorkflowTrigger) : WorkflowAction

    data class Tool(val name: String, val arguments: Map<String, WorkflowValue>) : WorkflowAction

    data class Agent(val prompt: WorkflowValue) : WorkflowAction

    data class Condition(val left: WorkflowValue, val operator: WorkflowComparison, val right: WorkflowValue) : WorkflowAction

    data class Logic(val operator: WorkflowLogic) : WorkflowAction

    data class Extract(val operation: WorkflowExtraction) : WorkflowAction
}

enum class WorkflowTrigger { MANUAL, SCHEDULE }

enum class WorkflowComparison { EQ, NE, GT, GTE, LT, LTE, CONTAINS, NOT_CONTAINS, IN, NOT_IN }

enum class WorkflowLogic { AND, OR }

sealed interface WorkflowValue {
    data class Literal(val value: JsonValue) : WorkflowValue

    data class NodeOutput(val nodeId: String) : WorkflowValue
}

sealed interface WorkflowEdgeRule {
    data object Default : WorkflowEdgeRule

    data object OnSuccess : WorkflowEdgeRule

    data object OnError : WorkflowEdgeRule

    data class BooleanResult(val expected: Boolean) : WorkflowEdgeRule

    data class TextMatch(val pattern: String) : WorkflowEdgeRule
}
