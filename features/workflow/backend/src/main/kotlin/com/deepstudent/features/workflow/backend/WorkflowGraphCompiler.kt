package com.deepstudent.features.workflow.backend

import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowTrigger
import java.util.Collections

enum class WorkflowGraphError {
    LIMIT_EXCEEDED,
    INVALID_NODE_ID,
    DUPLICATE_NODE,
    NO_TRIGGER,
    DUPLICATE_EDGE,
    MISSING_NODE,
    TRIGGER_HAS_INPUT,
    INVALID_EDGE_PATTERN,
    CYCLE,
}

sealed interface WorkflowCompilation {
    data class Ready(val workflow: CompiledWorkflow) : WorkflowCompilation

    data class Rejected(val error: WorkflowGraphError) : WorkflowCompilation
}

class CompiledWorkflow internal constructor(
    orderedNodes: List<WorkflowNode>,
    incomingEdges: Map<String, List<WorkflowEdge>>,
    outgoing: Map<String, List<String>>,
) {
    val orderedNodes: List<WorkflowNode> = Collections.unmodifiableList(ArrayList(orderedNodes))

    val incomingEdges: Map<String, List<WorkflowEdge>> = Collections.unmodifiableMap(
        incomingEdges.mapValues { Collections.unmodifiableList(ArrayList(it.value)) },
    )

    private val outgoing: Map<String, List<String>> = Collections.unmodifiableMap(
        outgoing.mapValues { Collections.unmodifiableList(ArrayList(it.value)) },
    )

    fun orderedFor(kind: WorkflowTrigger, triggerId: String? = null): List<WorkflowNode> {
        val selected = orderedNodes.filter { node ->
            val action = node.action
            action is WorkflowAction.Trigger &&
                action.kind == kind &&
                (triggerId == null || node.id == triggerId)
        }
        if (selected.isEmpty()) return emptyList()
        val reachable = reachableFrom(selected.map { it.id }, outgoing)
        return orderedNodes.filter { it.id in reachable }
    }
}

object WorkflowGraphCompiler {
    fun compile(graph: WorkflowGraph): WorkflowCompilation {
        val nodes = freezeNodes(graph.nodes)
        val edges = freezeEdges(graph.edges)
        val references = nodes.flatMap(::nodeReferences)
        validateGraph(nodes, edges, references)?.let { return WorkflowCompilation.Rejected(it) }

        val outgoing = dependencyAdjacency(nodes, edges, references)
        val ordered = stableTopologicalOrder(nodes, outgoing)
            ?: return WorkflowCompilation.Rejected(WorkflowGraphError.CYCLE)
        return WorkflowCompilation.Ready(
            CompiledWorkflow(ordered, incomingEdges(nodes, edges), outgoing),
        )
    }
}
