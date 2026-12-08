package com.deepstudent.features.workflow.backend

import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowNode
import java.util.Collections

internal fun dependencyAdjacency(
    nodes: List<WorkflowNode>,
    edges: List<WorkflowEdge>,
    references: List<GraphReference>,
): Map<String, List<String>> {
    val adjacent = LinkedHashMap<String, LinkedHashSet<String>>()
    nodes.forEach { adjacent[it.id] = LinkedHashSet() }
    edges.forEach { adjacent.getValue(it.from) += it.to }
    references.forEach { adjacent.getValue(it.source) += it.target }
    return Collections.unmodifiableMap(
        adjacent.mapValues { Collections.unmodifiableList(ArrayList(it.value)) },
    )
}

internal fun stableTopologicalOrder(nodes: List<WorkflowNode>, outgoing: Map<String, List<String>>): List<WorkflowNode>? {
    val indexById = nodes.withIndex().associate { it.value.id to it.index }
    val indegree = nodes.associateTo(LinkedHashMap()) { it.id to 0 }
    outgoing.forEach { (_, targets) -> targets.forEach { indegree[it] = indegree.getValue(it) + 1 } }

    val available = indegree.filterValues { it == 0 }.keys.mapNotNull(indexById::get).sorted().toMutableList()
    val ordered = ArrayList<WorkflowNode>(nodes.size)
    while (available.isNotEmpty()) {
        val index = available.removeAt(0)
        val node = nodes[index]
        ordered += node
        outgoing[node.id].orEmpty().forEach { target ->
            val remaining = indegree.getValue(target) - 1
            indegree[target] = remaining
            if (remaining == 0) insertByIndex(available, indexById.getValue(target))
        }
    }
    return if (ordered.size == nodes.size) ordered else null
}

private fun insertByIndex(available: MutableList<Int>, index: Int) {
    val position = available.binarySearch(index).let { if (it < 0) -it - 1 else it }
    available.add(position, index)
}

internal fun reachableFrom(startIds: Collection<String>, outgoing: Map<String, List<String>>): Set<String> {
    val reachable = LinkedHashSet<String>()
    val queue = ArrayDeque<String>()
    startIds.forEach { start ->
        if (reachable.add(start)) queue.addLast(start)
    }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        outgoing[current].orEmpty().forEach { target ->
            if (reachable.add(target)) queue.addLast(target)
        }
    }
    return reachable
}
