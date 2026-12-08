package com.deepstudent.features.workflow.backend.execution

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowNodeState
import kotlin.coroutines.CoroutineContext

internal object WorkflowBranchRules {
    fun activates(edge: WorkflowEdge, sourceAction: WorkflowAction?, sourceState: WorkflowNodeState?, context: CoroutineContext): Boolean {
        if (sourceState !is WorkflowNodeState.Succeeded && sourceState !is WorkflowNodeState.Failed) return false
        return when (val rule = edge.rule) {
            WorkflowEdgeRule.Default -> defaultActivates(sourceAction, sourceState)
            WorkflowEdgeRule.OnSuccess -> sourceState is WorkflowNodeState.Succeeded
            WorkflowEdgeRule.OnError -> sourceState is WorkflowNodeState.Failed
            is WorkflowEdgeRule.BooleanResult -> booleanResultMatches(sourceState, rule.expected)
            is WorkflowEdgeRule.TextMatch -> textMatchMatches(sourceState, rule.pattern, context)
        }
    }

    private fun defaultActivates(sourceAction: WorkflowAction?, sourceState: WorkflowNodeState): Boolean {
        val succeeded = sourceState as? WorkflowNodeState.Succeeded ?: return false
        return if (sourceAction is WorkflowAction.Condition || sourceAction is WorkflowAction.Logic) {
            WorkflowValues.boolean(succeeded.value) == true
        } else {
            true
        }
    }

    private fun booleanResultMatches(sourceState: WorkflowNodeState, expected: Boolean): Boolean {
        val succeeded = sourceState as? WorkflowNodeState.Succeeded ?: return false
        return WorkflowValues.boolean(succeeded.value) == expected
    }

    private fun textMatchMatches(state: WorkflowNodeState, pattern: String, context: CoroutineContext): Boolean {
        val succeeded = state as? WorkflowNodeState.Succeeded ?: return false
        val text = WorkflowValues.text(succeeded.value)
        return WorkflowRegexes.contains(pattern, text, context)
    }
}
