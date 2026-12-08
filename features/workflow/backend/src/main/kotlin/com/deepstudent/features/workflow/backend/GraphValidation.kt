package com.deepstudent.features.workflow.backend

import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowNode

private val NODE_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

internal fun validateGraph(nodes: List<WorkflowNode>, edges: List<WorkflowEdge>, references: List<GraphReference>): WorkflowGraphError? {
    validateLimits(nodes, edges, references)?.let { return it }
    validateNodeIdentity(nodes)?.let { return it }
    validateTriggerPresence(nodes)?.let { return it }
    validateEdgeStructure(nodes, edges)?.let { return it }
    validateEdgeRules(edges)?.let { return it }
    validateDuplicateEdges(edges)?.let { return it }
    return validateReferenceTargets(nodes, references)
}

private fun validateLimits(nodes: List<WorkflowNode>, edges: List<WorkflowEdge>, references: List<GraphReference>): WorkflowGraphError? =
    when {
        nodes.size > MAX_NODES || edges.size > MAX_CONTROL_EDGES || references.size > MAX_REFERENCES ->
            WorkflowGraphError.LIMIT_EXCEEDED

        else -> null
    }

private fun validateNodeIdentity(nodes: List<WorkflowNode>): WorkflowGraphError? {
    if (nodes.any { !NODE_ID_PATTERN.matches(it.id) }) return WorkflowGraphError.INVALID_NODE_ID
    val uniqueIds = nodes.mapTo(HashSet()) { it.id }
    return if (uniqueIds.size == nodes.size) null else WorkflowGraphError.DUPLICATE_NODE
}

private fun validateTriggerPresence(nodes: List<WorkflowNode>): WorkflowGraphError? =
    if (nodes.any { it.action is WorkflowAction.Trigger }) null else WorkflowGraphError.NO_TRIGGER

private fun validateEdgeStructure(nodes: List<WorkflowNode>, edges: List<WorkflowEdge>): WorkflowGraphError? {
    val nodeIds = nodes.mapTo(HashSet()) { it.id }
    val triggerIds = nodes.filter { it.action is WorkflowAction.Trigger }.mapTo(HashSet()) { it.id }
    for (edge in edges) {
        if (edge.from !in nodeIds || edge.to !in nodeIds) return WorkflowGraphError.MISSING_NODE
        if (edge.from == edge.to) return WorkflowGraphError.CYCLE
        if (edge.to in triggerIds) return WorkflowGraphError.TRIGGER_HAS_INPUT
    }
    return null
}

private fun validateEdgeRules(edges: List<WorkflowEdge>): WorkflowGraphError? {
    for (edge in edges) {
        val rule = edge.rule
        if (rule is WorkflowEdgeRule.TextMatch && !isValidPattern(rule.pattern)) {
            return WorkflowGraphError.INVALID_EDGE_PATTERN
        }
    }
    return null
}

private fun isValidPattern(pattern: String): Boolean =
    pattern.codePointCount(0, pattern.length) <= MAX_EDGE_PATTERN_CHARS && runCatching { Regex(pattern) }.isSuccess

private fun validateDuplicateEdges(edges: List<WorkflowEdge>): WorkflowGraphError? {
    val seen = HashSet<Triple<String, String, WorkflowEdgeRule>>()
    for (edge in edges) {
        if (!seen.add(Triple(edge.from, edge.to, edge.rule))) return WorkflowGraphError.DUPLICATE_EDGE
    }
    return null
}

private fun validateReferenceTargets(nodes: List<WorkflowNode>, references: List<GraphReference>): WorkflowGraphError? {
    val nodeIds = nodes.mapTo(HashSet()) { it.id }
    return if (references.all { it.source in nodeIds }) null else WorkflowGraphError.MISSING_NODE
}

internal const val MAX_NODES = 128
internal const val MAX_CONTROL_EDGES = 512
internal const val MAX_REFERENCES = 1024
private const val MAX_EDGE_PATTERN_CHARS = 256
