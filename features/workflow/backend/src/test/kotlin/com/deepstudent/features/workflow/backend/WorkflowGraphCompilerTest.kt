package com.deepstudent.features.workflow.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowGraphCompilerTest {
    @Test
    fun parameterReferencesJoinTopologyAndTriggerScopeIsExact() {
        val merge = tool("merge", mapOf("input" to WorkflowValue.NodeOutput("first")))
        val second = tool("second")
        val first = tool("first")
        val manual = trigger("manual", WorkflowTrigger.MANUAL)
        val scheduled = trigger("scheduled", WorkflowTrigger.SCHEDULE)
        val other = tool("other")
        val graph = WorkflowGraph(
            nodes = listOf(merge, second, first, manual, scheduled, other),
            edges = listOf(
                edge("manual", "second"),
                edge("manual", "first"),
                edge("second", "merge"),
                edge("scheduled", "other"),
                edge("first", "merge"),
            ),
        )

        val ready = ready(graph)
        val orderedIds = ready.orderedNodes.map { it.id }
        assertTrue(orderedIds.indexOf("first") < orderedIds.indexOf("merge"))
        assertTrue(orderedIds.indexOf("second") < orderedIds.indexOf("merge"))
        assertEquals(
            listOf("manual", "second", "first", "merge"),
            ready.orderedFor(WorkflowTrigger.MANUAL).map { it.id },
        )
        assertEquals(
            listOf("scheduled", "other"),
            ready.orderedFor(WorkflowTrigger.SCHEDULE, "scheduled").map { it.id },
        )
        assertEquals(emptyList<String>(), ready.orderedFor(WorkflowTrigger.SCHEDULE, "manual").map { it.id })
        assertEquals(emptyList<String>(), ready.orderedFor(WorkflowTrigger.MANUAL, "missing").map { it.id })
    }

    @Test
    fun referenceOnlyConsumerIsReachableAndOrdered() {
        val manual = trigger("manual", WorkflowTrigger.MANUAL)
        val source = tool("source")
        val consumer = tool("consumer", mapOf("value" to WorkflowValue.NodeOutput("source")))
        val graph = WorkflowGraph(
            nodes = listOf(manual, source, consumer),
            edges = listOf(edge("manual", "source")),
        )

        val ready = ready(graph)
        assertEquals(listOf("source", "consumer"), ready.orderedNodes.map { it.id }.filter { it != "manual" })
        assertEquals(
            listOf("manual", "source", "consumer"),
            ready.orderedFor(WorkflowTrigger.MANUAL).map { it.id },
        )
    }

    @Test
    fun implicitReferenceCyclesControlSelfLoopsAndDetachedCyclesAreRejected() {
        val implicit = WorkflowGraph(
            nodes = listOf(
                trigger("manual", WorkflowTrigger.MANUAL),
                tool("a", mapOf("value" to WorkflowValue.NodeOutput("b"))),
                tool("b"),
            ),
            edges = listOf(edge("manual", "a"), edge("a", "b")),
        )
        assertRejected(WorkflowGraphError.CYCLE, implicit)

        val selfLoop = WorkflowGraph(
            nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), tool("a")),
            edges = listOf(edge("manual", "a"), edge("a", "a")),
        )
        assertRejected(WorkflowGraphError.CYCLE, selfLoop)

        val detached = WorkflowGraph(
            nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), tool("a"), tool("b")),
            edges = listOf(edge("a", "b"), edge("b", "a")),
        )
        assertRejected(WorkflowGraphError.CYCLE, detached)
    }

    @Test
    fun badInputsAreRejectedWithExactErrors() {
        assertRejected(
            WorkflowGraphError.DUPLICATE_NODE,
            WorkflowGraph(
                nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), tool("dup"), tool("dup")),
                edges = listOf(edge("manual", "dup")),
            ),
        )
        assertRejected(
            WorkflowGraphError.MISSING_NODE,
            WorkflowGraph(
                nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), tool("a")),
                edges = listOf(edge("manual", "ghost")),
            ),
        )
        val danglingConcat = WorkflowNode(
            "consumer",
            "consumer",
            WorkflowAction.Extract(
                WorkflowExtraction.Concat(
                    listOf(WorkflowValue.Literal(JsonValue.text("prefix")), WorkflowValue.NodeOutput("ghost")),
                ),
            ),
        )
        assertRejected(
            WorkflowGraphError.MISSING_NODE,
            WorkflowGraph(
                nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), danglingConcat),
                edges = listOf(edge("manual", "consumer")),
            ),
        )
        assertRejected(
            WorkflowGraphError.TRIGGER_HAS_INPUT,
            WorkflowGraph(
                nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), tool("a")),
                edges = listOf(edge("a", "manual")),
            ),
        )
        assertRejected(
            WorkflowGraphError.NO_TRIGGER,
            WorkflowGraph(nodes = listOf(tool("a")), edges = emptyList()),
        )
        assertRejected(
            WorkflowGraphError.DUPLICATE_EDGE,
            WorkflowGraph(
                nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), tool("a")),
                edges = listOf(edge("manual", "a"), edge("manual", "a")),
            ),
        )
        val tooManyNodes = listOf(trigger("manual", WorkflowTrigger.MANUAL)) + (1..128).map { tool("node$it") }
        assertRejected(
            WorkflowGraphError.LIMIT_EXCEEDED,
            WorkflowGraph(nodes = tooManyNodes, edges = emptyList()),
        )
        assertRejected(
            WorkflowGraphError.INVALID_EDGE_PATTERN,
            WorkflowGraph(
                nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), tool("a")),
                edges = listOf(WorkflowEdge("manual", "a", WorkflowEdgeRule.TextMatch("["))),
            ),
        )
    }

    @Test
    fun sameEndpointsWithDifferentRulesAreAllowed() {
        val graph = WorkflowGraph(
            nodes = listOf(trigger("manual", WorkflowTrigger.MANUAL), tool("a"), tool("b")),
            edges = listOf(
                edge("manual", "a"),
                WorkflowEdge("a", "b", WorkflowEdgeRule.Default),
                WorkflowEdge("a", "b", WorkflowEdgeRule.OnSuccess),
                WorkflowEdge("a", "b", WorkflowEdgeRule.BooleanResult(true)),
                WorkflowEdge("a", "b", WorkflowEdgeRule.TextMatch("ok")),
            ),
        )
        val ready = ready(graph)
        assertEquals(4, ready.incomingEdges.getValue("b").size)
        assertEquals(listOf("manual", "a", "b"), ready.orderedFor(WorkflowTrigger.MANUAL).map { it.id })
    }

    @Test
    fun compiledSnapshotSurvivesMutableInputChanges() {
        val arguments = mutableMapOf<String, WorkflowValue>(
            "count" to WorkflowValue.Literal(JsonValue.integer(9007199254740993L)),
            "missing" to WorkflowValue.Literal(JsonValue.Null),
        )
        val nodes = mutableListOf(trigger("manual", WorkflowTrigger.MANUAL), tool("worker", arguments))
        val edges = mutableListOf(edge("manual", "worker"))
        val compiled = ready(WorkflowGraph(nodes, edges))

        nodes.clear()
        edges.clear()
        arguments.clear()
        arguments["replacement"] = WorkflowValue.Literal(JsonValue.text("changed"))

        assertEquals(listOf("manual", "worker"), compiled.orderedNodes.map { it.id })
        assertEquals(listOf("manual", "worker"), compiled.orderedFor(WorkflowTrigger.MANUAL).map { it.id })
        val worker = compiled.orderedNodes.single { it.id == "worker" }.action as WorkflowAction.Tool
        assertEquals(2, worker.arguments.size)
        assertEquals(
            "9007199254740993",
            (worker.arguments.getValue("count") as WorkflowValue.Literal).value.toString(),
        )
        assertEquals(JsonValue.Null, (worker.arguments.getValue("missing") as WorkflowValue.Literal).value)
        @Suppress("UNCHECKED_CAST")
        val mutableArguments = worker.arguments as MutableMap<String, WorkflowValue>
        assertThrows(UnsupportedOperationException::class.java) {
            mutableArguments["other"] = WorkflowValue.Literal(JsonValue.Null)
        }
        @Suppress("UNCHECKED_CAST")
        val mutableNodes = compiled.orderedNodes as MutableList<WorkflowNode>
        assertThrows(UnsupportedOperationException::class.java) { mutableNodes.clear() }
    }

    private fun assertRejected(error: WorkflowGraphError, graph: WorkflowGraph) {
        val result = WorkflowGraphCompiler.compile(graph)
        assertTrue("expected Rejected($error) but was $result", result is WorkflowCompilation.Rejected)
        assertEquals(error, (result as WorkflowCompilation.Rejected).error)
    }

    private fun ready(graph: WorkflowGraph): CompiledWorkflow {
        val result = WorkflowGraphCompiler.compile(graph)
        assertTrue("expected Ready but was $result", result is WorkflowCompilation.Ready)
        return (result as WorkflowCompilation.Ready).workflow
    }

    private fun trigger(id: String, kind: WorkflowTrigger): WorkflowNode = WorkflowNode(id, id, WorkflowAction.Trigger(kind))

    private fun tool(id: String, arguments: Map<String, WorkflowValue> = emptyMap()): WorkflowNode =
        WorkflowNode(id, id, WorkflowAction.Tool("tool", arguments))

    private fun edge(from: String, to: String): WorkflowEdge = WorkflowEdge(from, to)
}
