package com.deepstudent.features.workflow.backend

import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowValue
import java.util.Collections

internal data class GraphReference(val source: String, val target: String)

internal fun freezeNodes(nodes: List<WorkflowNode>): List<WorkflowNode> = Collections.unmodifiableList(nodes.map(::freezeNode))

internal fun freezeEdges(edges: List<WorkflowEdge>): List<WorkflowEdge> = Collections.unmodifiableList(ArrayList(edges))

private fun freezeNode(node: WorkflowNode): WorkflowNode = when (val action = node.action) {
    is WorkflowAction.Tool -> node.copy(
        action = action.copy(arguments = Collections.unmodifiableMap(LinkedHashMap(action.arguments))),
    )

    is WorkflowAction.Extract -> node.copy(action = action.copy(operation = freezeExtraction(action.operation)))

    else -> node
}

private fun freezeExtraction(operation: WorkflowExtraction): WorkflowExtraction = when (operation) {
    is WorkflowExtraction.Concat ->
        operation.copy(values = Collections.unmodifiableList(ArrayList(operation.values)))

    else -> operation
}

internal fun nodeReferences(node: WorkflowNode): List<GraphReference> = when (val action = node.action) {
    is WorkflowAction.Trigger, is WorkflowAction.Logic -> emptyList()

    is WorkflowAction.Tool -> action.arguments.values.mapNotNull { outputReference(it, node.id) }

    is WorkflowAction.Agent -> listOfNotNull(outputReference(action.prompt, node.id))

    is WorkflowAction.Condition -> listOfNotNull(
        outputReference(action.left, node.id),
        outputReference(action.right, node.id),
    )

    is WorkflowAction.Extract -> extractionReferences(action.operation, node.id)
}

private fun extractionReferences(operation: WorkflowExtraction, ownerId: String): List<GraphReference> = when (operation) {
    is WorkflowExtraction.Regex -> listOfNotNull(outputReference(operation.source, ownerId))
    is WorkflowExtraction.Json -> listOfNotNull(outputReference(operation.source, ownerId))
    is WorkflowExtraction.Substring -> listOfNotNull(outputReference(operation.source, ownerId))
    is WorkflowExtraction.Concat -> operation.values.mapNotNull { outputReference(it, ownerId) }
    is WorkflowExtraction.RandomInt, is WorkflowExtraction.RandomString -> emptyList()
}

private fun outputReference(value: WorkflowValue, ownerId: String): GraphReference? =
    (value as? WorkflowValue.NodeOutput)?.let { GraphReference(it.nodeId, ownerId) }

internal fun incomingEdges(nodes: List<WorkflowNode>, edges: List<WorkflowEdge>): Map<String, List<WorkflowEdge>> {
    val byTarget = edges.groupBy { it.to }
    return nodes.associate { node -> node.id to byTarget[node.id].orEmpty() }
}
