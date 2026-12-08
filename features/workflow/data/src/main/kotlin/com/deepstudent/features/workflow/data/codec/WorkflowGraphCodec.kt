package com.deepstudent.features.workflow.data.codec

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowPosition

internal class WorkflowGraphCodec {
    fun encode(graph: WorkflowGraph): JsonValue.Object = JsonValue.obj(
        "version" to JsonValue.integer(FORMAT_VERSION.toLong()),
        "nodes" to JsonValue.array(graph.nodes.map(::encodeNode)),
        "edges" to JsonValue.array(graph.edges.map(::encodeEdge)),
    )

    fun decode(value: JsonValue.Object): WorkflowGraph {
        val version = JsonFields.integer(value, "version", "version")
        if (version != FORMAT_VERSION.toLong()) JsonFields.fieldError("version", "is not a supported graph format")
        val nodes = WorkflowCodecSupport.requiredArray(value, "nodes", "nodes").mapIndexed { index, item ->
            decodeNode(asObject(item, "nodes[$index]"), "nodes[$index]")
        }
        val edges = WorkflowCodecSupport.requiredArray(value, "edges", "edges").mapIndexed { index, item ->
            decodeEdge(asObject(item, "edges[$index]"), "edges[$index]")
        }
        return WorkflowGraph(java.util.Collections.unmodifiableList(nodes), java.util.Collections.unmodifiableList(edges))
    }

    private fun encodeNode(node: WorkflowNode): JsonValue.Object = JsonValue.obj(
        "id" to JsonValue.text(node.id),
        "name" to JsonValue.text(node.name),
        "x" to JsonValue.integer(node.position.x.toLong()),
        "y" to JsonValue.integer(node.position.y.toLong()),
        "action" to WorkflowActionCodec.encode(node.action),
    )

    private fun decodeNode(value: JsonValue.Object, path: String): WorkflowNode = WorkflowNode(
        id = JsonFields.string(value, "id", "$path.id"),
        name = JsonFields.string(value, "name", "$path.name"),
        action = WorkflowActionCodec.decode(asObject(value["action"], "$path.action"), "$path.action"),
        position = WorkflowPosition(
            WorkflowCodecSupport.intValue(value, "x", "$path.x"),
            WorkflowCodecSupport.intValue(value, "y", "$path.y"),
        ),
    )

    private fun encodeEdge(edge: WorkflowEdge): JsonValue.Object = JsonValue.obj(
        "from" to JsonValue.text(edge.from),
        "to" to JsonValue.text(edge.to),
        "rule" to WorkflowEdgeRuleCodec.encode(edge.rule),
    )

    private fun decodeEdge(value: JsonValue.Object, path: String): WorkflowEdge = WorkflowEdge(
        from = JsonFields.string(value, "from", "$path.from"),
        to = JsonFields.string(value, "to", "$path.to"),
        rule = WorkflowEdgeRuleCodec.decode(asObject(value["rule"], "$path.rule"), "$path.rule"),
    )

    private fun asObject(value: JsonValue?, path: String): JsonValue.Object =
        value as? JsonValue.Object ?: JsonFields.fieldError(path, "must be an object")

    private companion object {
        const val FORMAT_VERSION = 1
    }
}
