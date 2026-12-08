package com.deepstudent.features.workflow.backend.execution

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowCallResult
import com.deepstudent.features.workflow.api.WorkflowComparison
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowLogic
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowNodeObserver
import com.deepstudent.features.workflow.api.WorkflowNodePorts
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowRunInput
import com.deepstudent.features.workflow.api.WorkflowRunStatus
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import com.deepstudent.features.workflow.backend.WorkflowCompilation
import com.deepstudent.features.workflow.backend.WorkflowGraphCompiler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowExecutorTest {
    @Test
    fun manualTriggerCallsToolAndRecordsOutput() {
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode(
                    "add",
                    "add",
                    WorkflowAction.Tool(
                        name = "arithmetic.add",
                        arguments = mapOf(
                            "a" to WorkflowValue.Literal(JsonValue.integer(2)),
                            "b" to WorkflowValue.Literal(JsonValue.integer(3)),
                        ),
                    ),
                ),
            ),
            edges = listOf(WorkflowEdge("m", "add")),
        )
        val compiled = (WorkflowGraphCompiler.compile(graph) as WorkflowCompilation.Ready).workflow
        val port = RecordingPorts()

        val result = runBlocking {
            WorkflowExecutor().run(compiled, WorkflowRunInput(WorkflowTrigger.MANUAL), port)
        }

        assertEquals(1, port.toolCalls.size)
        assertEquals("arithmetic.add", port.toolCalls.single().name)
        assertEquals(
            JsonValue.Object.of("a" to JsonValue.integer(2), "b" to JsonValue.integer(3)),
            port.toolCalls.single().arguments,
        )
        assertEquals(WorkflowRunStatus.SUCCESS, result.status)
        val state = result.nodes.getValue("add")
        assertTrue(state is WorkflowNodeState.Succeeded)
        assertEquals(JsonValue.integer(5), (state as WorkflowNodeState.Succeeded).value)
    }

    @Test
    fun failedNodeSelectsOnlyErrorEdge() = runBlocking {
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode("bad", "bad", WorkflowAction.Tool("tool.bad", emptyMap())),
                WorkflowNode("error", "error", WorkflowAction.Tool("tool.error", emptyMap())),
                WorkflowNode("success", "success", WorkflowAction.Tool("tool.success", emptyMap())),
            ),
            edges = listOf(
                WorkflowEdge("m", "bad"),
                WorkflowEdge("bad", "error", WorkflowEdgeRule.OnError),
                WorkflowEdge("bad", "success", WorkflowEdgeRule.OnSuccess),
            ),
        )
        val port = ScriptedPorts(mapOf("bad" to WorkflowCallResult.Failure("E_BAD")))
        val result = WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), port)

        assertEquals(listOf("bad", "error"), port.toolCalls.map { it.nodeId })
        assertEquals(WorkflowRunStatus.SUCCESS, result.status)
        assertTrue(result.nodes.getValue("bad") is WorkflowNodeState.Failed)
        assertTrue(result.nodes.getValue("error") is WorkflowNodeState.Succeeded)
        assertTrue(result.nodes.getValue("success") is WorkflowNodeState.Skipped)

        val removal = graph.copy(edges = graph.edges.filterNot { it.rule == WorkflowEdgeRule.OnError })
        val removalPort = ScriptedPorts(mapOf("bad" to WorkflowCallResult.Failure("E_BAD")))
        val removalResult = WorkflowExecutor().run(compiled(removal), WorkflowRunInput(WorkflowTrigger.MANUAL), removalPort)
        assertEquals(listOf("bad"), removalPort.toolCalls.map { it.nodeId })
        assertEquals(WorkflowRunStatus.FAILED, removalResult.status)
    }

    @Test
    fun cancelInToolNeverStartsNextNode() = runBlocking {
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode("first", "first", WorkflowAction.Tool("tool.first", emptyMap())),
                WorkflowNode("next", "next", WorkflowAction.Tool("tool.next", emptyMap())),
            ),
            edges = listOf(WorkflowEdge("m", "first"), WorkflowEdge("first", "next")),
        )
        val entered = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val port = object : WorkflowNodePorts {
            override suspend fun invokeTool(nodeId: String, name: String, arguments: JsonValue.Object): WorkflowCallResult {
                calls += nodeId
                if (nodeId == "first") {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                return WorkflowCallResult.Success(JsonValue.Null)
            }

            override suspend fun invokeAgent(nodeId: String, prompt: String): WorkflowCallResult =
                throw UnsupportedOperationException("agent not expected")
        }
        val job = launch(Dispatchers.Default) {
            WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), port)
        }
        entered.await()
        assertEquals(listOf("first"), calls)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(listOf("first"), calls)
    }

    @Test
    fun otherTriggerCannotRunViaReference() = runBlocking {
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode("scheduled", "scheduled", WorkflowAction.Trigger(WorkflowTrigger.SCHEDULE)),
                WorkflowNode("manualTool", "manualTool", WorkflowAction.Tool("tool.manual", emptyMap())),
                WorkflowNode(
                    "hidden",
                    "hidden",
                    WorkflowAction.Tool(
                        "tool.hidden",
                        mapOf("value" to WorkflowValue.NodeOutput("manualTool")),
                    ),
                ),
            ),
            edges = listOf(
                WorkflowEdge("m", "manualTool"),
                WorkflowEdge("scheduled", "hidden"),
            ),
        )
        val port = ScriptedPorts()
        val result = WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), port)

        assertEquals(listOf("manualTool"), port.toolCalls.map { it.nodeId })
        assertEquals(WorkflowRunStatus.SUCCESS, result.status)
        assertEquals(WorkflowNodeState.Skipped, result.nodes.getValue("hidden"))
    }

    @Test
    fun conditionConcatAgentFlowAndFalseBranchSkip() = runBlocking {
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("manual", "manual", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode(
                    "add",
                    "add",
                    WorkflowAction.Tool(
                        "arithmetic.add",
                        mapOf("a" to WorkflowValue.Literal(JsonValue.integer(2)), "b" to WorkflowValue.Literal(JsonValue.integer(3))),
                    ),
                ),
                WorkflowNode(
                    "check",
                    "check",
                    WorkflowAction.Condition(
                        WorkflowValue.NodeOutput("add"),
                        WorkflowComparison.EQ,
                        WorkflowValue.Literal(JsonValue.integer(5)),
                    ),
                ),
                WorkflowNode(
                    "ok",
                    "ok",
                    WorkflowAction.Extract(
                        WorkflowExtraction.Concat(
                            listOf(
                                WorkflowValue.Literal(JsonValue.text("n=")),
                                WorkflowValue.NodeOutput("add"),
                            ),
                        ),
                    ),
                ),
                WorkflowNode("skip", "skip", WorkflowAction.Tool("tool.skip", emptyMap())),
                WorkflowNode("agent", "agent", WorkflowAction.Agent(WorkflowValue.NodeOutput("ok"))),
            ),
            edges = listOf(
                WorkflowEdge("manual", "add"),
                WorkflowEdge("add", "check"),
                WorkflowEdge("check", "ok"),
                WorkflowEdge("check", "skip", WorkflowEdgeRule.BooleanResult(false)),
                WorkflowEdge("ok", "agent"),
            ),
        )
        val port = ScriptedPorts(
            failures = emptyMap(),
            results = mapOf(
                "add" to WorkflowCallResult.Success(JsonValue.integer(5)),
                "agent" to WorkflowCallResult.Success(JsonValue.text("agent-done")),
            ),
        )
        val observed = mutableListOf<Pair<String, WorkflowNodeState>>()
        val observer = WorkflowNodeObserver { nodeId, state -> observed += nodeId to state }

        val result = WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), port, observer)

        assertEquals(listOf("add"), port.toolCalls.map { it.nodeId })
        assertEquals("arithmetic.add", port.toolCalls.single().name)
        assertEquals(listOf("n=5"), port.agentCalls)
        assertEquals(WorkflowRunStatus.SUCCESS, result.status)
        assertEquals(JsonValue.Bool(true), (result.nodes.getValue("check") as WorkflowNodeState.Succeeded).value)
        assertEquals(JsonValue.text("n=5"), (result.nodes.getValue("ok") as WorkflowNodeState.Succeeded).value)
        assertEquals(WorkflowNodeState.Skipped, result.nodes.getValue("skip"))
        assertEquals(
            listOf(
                "manual" to WorkflowNodeState.Succeeded::class.java,
                "add" to WorkflowNodeState.Running::class.java,
                "add" to WorkflowNodeState.Succeeded::class.java,
                "check" to WorkflowNodeState.Running::class.java,
                "check" to WorkflowNodeState.Succeeded::class.java,
                "ok" to WorkflowNodeState.Running::class.java,
                "ok" to WorkflowNodeState.Succeeded::class.java,
                "skip" to WorkflowNodeState.Skipped::class.java,
                "agent" to WorkflowNodeState.Running::class.java,
                "agent" to WorkflowNodeState.Succeeded::class.java,
            ),
            observed.map { (nodeId, state) -> nodeId to state::class.java },
        )
    }

    @Test
    fun adjacentLargeNumbersCompareExactly() = runBlocking {
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode(
                    "eq",
                    "eq",
                    WorkflowAction.Condition(
                        WorkflowValue.Literal(JsonValue.integer(9007199254740993L)),
                        WorkflowComparison.EQ,
                        WorkflowValue.Literal(JsonValue.integer(9007199254740992L)),
                    ),
                ),
                WorkflowNode(
                    "ne",
                    "ne",
                    WorkflowAction.Condition(
                        WorkflowValue.Literal(JsonValue.integer(9007199254740993L)),
                        WorkflowComparison.NE,
                        WorkflowValue.Literal(JsonValue.integer(9007199254740992L)),
                    ),
                ),
            ),
            edges = listOf(WorkflowEdge("m", "eq"), WorkflowEdge("m", "ne")),
        )

        val result = WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), ScriptedPorts())

        assertEquals(WorkflowRunStatus.SUCCESS, result.status)
        assertEquals(JsonValue.Bool(false), (result.nodes.getValue("eq") as WorkflowNodeState.Succeeded).value)
        assertEquals(JsonValue.Bool(true), (result.nodes.getValue("ne") as WorkflowNodeState.Succeeded).value)
    }

    @Test
    fun logicAndOrReadTrueAndFalseInputs() = runBlocking {
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode(
                    "yes",
                    "yes",
                    WorkflowAction.Condition(
                        WorkflowValue.Literal(JsonValue.integer(1)),
                        WorkflowComparison.EQ,
                        WorkflowValue.Literal(JsonValue.integer(1)),
                    ),
                ),
                WorkflowNode(
                    "no",
                    "no",
                    WorkflowAction.Condition(
                        WorkflowValue.Literal(JsonValue.integer(1)),
                        WorkflowComparison.EQ,
                        WorkflowValue.Literal(JsonValue.integer(2)),
                    ),
                ),
                WorkflowNode("and", "and", WorkflowAction.Logic(WorkflowLogic.AND)),
                WorkflowNode("or", "or", WorkflowAction.Logic(WorkflowLogic.OR)),
            ),
            edges = listOf(
                WorkflowEdge("m", "yes"),
                WorkflowEdge("m", "no"),
                WorkflowEdge("yes", "and"),
                WorkflowEdge("no", "and"),
                WorkflowEdge("yes", "or"),
                WorkflowEdge("no", "or"),
            ),
        )

        val result = WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), ScriptedPorts())

        assertEquals(WorkflowRunStatus.SUCCESS, result.status)
        assertEquals(JsonValue.Bool(false), (result.nodes.getValue("and") as WorkflowNodeState.Succeeded).value)
        assertEquals(JsonValue.Bool(true), (result.nodes.getValue("or") as WorkflowNodeState.Succeeded).value)
    }

    @Test
    fun extractRegexJsonSubstringValues() = runBlocking {
        fun extract(id: String, operation: WorkflowExtraction) = WorkflowNode(id, id, WorkflowAction.Extract(operation))
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                extract(
                    "regex",
                    WorkflowExtraction.Regex(
                        WorkflowValue.Literal(JsonValue.text("order-42-x")),
                        "order-([0-9]+)-",
                        1,
                    ),
                ),
                extract(
                    "miss",
                    WorkflowExtraction.Regex(WorkflowValue.Literal(JsonValue.text("abc")), "z+", 0, "fallback"),
                ),
                extract(
                    "json",
                    WorkflowExtraction.Json(
                        WorkflowValue.Literal(JsonValue.text("""{"a":{"b":[9007199254740993,"x"]}}""")),
                        "a.b[0]",
                    ),
                ),
                extract(
                    "jsonMissing",
                    WorkflowExtraction.Json(WorkflowValue.Literal(JsonValue.text("""{"a":1}""")), "a.b[0]", "none"),
                ),
                extract(
                    "sub",
                    WorkflowExtraction.Substring(WorkflowValue.Literal(JsonValue.text("abcdef")), 2, 99),
                ),
                extract(
                    "subRest",
                    WorkflowExtraction.Substring(WorkflowValue.Literal(JsonValue.text("abcdef")), 2, -1),
                ),
                extract(
                    "subBad",
                    WorkflowExtraction.Substring(WorkflowValue.Literal(JsonValue.text("abc")), 9, 2, "short"),
                ),
            ),
            edges = listOf("regex", "miss", "json", "jsonMissing", "sub", "subRest", "subBad").map { WorkflowEdge("m", it) },
        )

        val result = WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), ScriptedPorts())

        assertEquals(WorkflowRunStatus.SUCCESS, result.status)
        assertEquals(JsonValue.text("42"), (result.nodes.getValue("regex") as WorkflowNodeState.Succeeded).value)
        assertEquals(JsonValue.text("fallback"), (result.nodes.getValue("miss") as WorkflowNodeState.Succeeded).value)
        assertEquals("9007199254740993", (result.nodes.getValue("json") as WorkflowNodeState.Succeeded).value.toString())
        assertEquals(JsonValue.text("none"), (result.nodes.getValue("jsonMissing") as WorkflowNodeState.Succeeded).value)
        assertEquals(JsonValue.text("cdef"), (result.nodes.getValue("sub") as WorkflowNodeState.Succeeded).value)
        assertEquals(JsonValue.text("cdef"), (result.nodes.getValue("subRest") as WorkflowNodeState.Succeeded).value)
        assertEquals(JsonValue.text("short"), (result.nodes.getValue("subBad") as WorkflowNodeState.Succeeded).value)
    }

    @Test
    fun randomExtractionsUseInclusiveBoundsAndFixedValues() = runBlocking {
        fun extract(id: String, operation: WorkflowExtraction) = WorkflowNode(id, id, WorkflowAction.Extract(operation))
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                extract("randInt", WorkflowExtraction.RandomInt(3, 5)),
                extract("fixedInt", WorkflowExtraction.RandomInt(3, 5, 7)),
                extract("inverted", WorkflowExtraction.RandomInt(9, 2)),
                extract("randStr", WorkflowExtraction.RandomString(8, "ab")),
                extract("fixedStr", WorkflowExtraction.RandomString(8, "ab", "fixed")),
            ),
            edges = listOf("randInt", "fixedInt", "inverted", "randStr", "fixedStr").map { WorkflowEdge("m", it) },
        )

        val result = WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), ScriptedPorts())

        assertEquals(WorkflowRunStatus.SUCCESS, result.status)
        val randomInt = (result.nodes.getValue("randInt") as WorkflowNodeState.Succeeded).value.toString().toInt()
        assertTrue("randInt=$randomInt", randomInt in 3..5)
        val inverted = (result.nodes.getValue("inverted") as WorkflowNodeState.Succeeded).value.toString().toInt()
        assertTrue("inverted=$inverted", inverted in 2..9)
        assertEquals("7", (result.nodes.getValue("fixedInt") as WorkflowNodeState.Succeeded).value.toString())
        val randomString = (result.nodes.getValue("randStr") as WorkflowNodeState.Succeeded).value as JsonValue.Text
        assertEquals(8, randomString.value.length)
        assertTrue(randomString.value.all { it == 'a' || it == 'b' })
        assertEquals(JsonValue.text("fixed"), (result.nodes.getValue("fixedStr") as WorkflowNodeState.Succeeded).value)
    }

    @Test
    fun oversizedTextReturnsRegexLimitWithoutCallingNextTool() = runBlocking {
        val hugeText = "a".repeat(16385)
        val extractGraph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode(
                    "extract",
                    "extract",
                    WorkflowAction.Extract(
                        WorkflowExtraction.Regex(WorkflowValue.Literal(JsonValue.text(hugeText)), "a"),
                    ),
                ),
                WorkflowNode("consumer", "consumer", WorkflowAction.Tool("tool.consumer", emptyMap())),
            ),
            edges = listOf(WorkflowEdge("m", "extract"), WorkflowEdge("extract", "consumer")),
        )
        val extractPort = ScriptedPorts()
        val extractResult = WorkflowExecutor().run(compiled(extractGraph), WorkflowRunInput(WorkflowTrigger.MANUAL), extractPort)

        assertEquals(emptyList<ToolCall>(), extractPort.toolCalls)
        assertEquals(WorkflowRunStatus.FAILED, extractResult.status)
        assertEquals(
            "WORKFLOW_REGEX_LIMIT",
            (extractResult.nodes.getValue("extract") as WorkflowNodeState.Failed).code,
        )
        assertEquals(WorkflowNodeState.Skipped, extractResult.nodes.getValue("consumer"))

        val textMatchGraph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode("source", "source", WorkflowAction.Tool("tool.source", emptyMap())),
                WorkflowNode("target", "target", WorkflowAction.Tool("tool.target", emptyMap())),
            ),
            edges = listOf(
                WorkflowEdge("m", "source"),
                WorkflowEdge("source", "target", WorkflowEdgeRule.TextMatch(".*")),
            ),
        )
        val textMatchPort = ScriptedPorts(results = mapOf("source" to WorkflowCallResult.Success(JsonValue.text(hugeText))))
        val textMatchResult = WorkflowExecutor().run(compiled(textMatchGraph), WorkflowRunInput(WorkflowTrigger.MANUAL), textMatchPort)

        assertEquals(listOf("source"), textMatchPort.toolCalls.map { it.nodeId })
        assertEquals(WorkflowRunStatus.FAILED, textMatchResult.status)
        assertEquals("WORKFLOW_REGEX_LIMIT", (textMatchResult.nodes.getValue("target") as WorkflowNodeState.Failed).code)
    }

    @Test
    fun failedSourceReferenceFailsConsumerWithoutCall() = runBlocking {
        val graph = WorkflowGraph(
            nodes = listOf(
                WorkflowNode("m", "m", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                WorkflowNode("bad", "bad", WorkflowAction.Tool("tool.bad", emptyMap())),
                WorkflowNode(
                    "consumer",
                    "consumer",
                    WorkflowAction.Tool("tool.consumer", mapOf("input" to WorkflowValue.NodeOutput("bad"))),
                ),
            ),
            edges = listOf(WorkflowEdge("m", "bad"), WorkflowEdge("m", "consumer")),
        )
        val port = ScriptedPorts(failures = mapOf("bad" to WorkflowCallResult.Failure("E_BAD")))

        val result = WorkflowExecutor().run(compiled(graph), WorkflowRunInput(WorkflowTrigger.MANUAL), port)

        assertEquals(listOf("bad"), port.toolCalls.map { it.nodeId })
        assertEquals(WorkflowRunStatus.FAILED, result.status)
        assertEquals(
            "WORKFLOW_INPUT_UNAVAILABLE",
            (result.nodes.getValue("consumer") as WorkflowNodeState.Failed).code,
        )
    }

    private fun compiled(graph: WorkflowGraph) = (WorkflowGraphCompiler.compile(graph) as WorkflowCompilation.Ready).workflow

    private class ScriptedPorts(
        private val failures: Map<String, WorkflowCallResult> = emptyMap(),
        private val results: Map<String, WorkflowCallResult> = emptyMap(),
    ) : WorkflowNodePorts {
        val toolCalls = mutableListOf<ToolCall>()
        val agentCalls = mutableListOf<String>()

        override suspend fun invokeTool(nodeId: String, name: String, arguments: JsonValue.Object): WorkflowCallResult {
            toolCalls += ToolCall(nodeId, name, arguments)
            return failures[nodeId] ?: results[nodeId] ?: WorkflowCallResult.Success(JsonValue.text(nodeId))
        }

        override suspend fun invokeAgent(nodeId: String, prompt: String): WorkflowCallResult {
            agentCalls += prompt
            return results[nodeId] ?: WorkflowCallResult.Success(JsonValue.text("agent"))
        }
    }

    private class RecordingPorts : WorkflowNodePorts {
        val toolCalls = mutableListOf<ToolCall>()

        override suspend fun invokeTool(nodeId: String, name: String, arguments: JsonValue.Object): WorkflowCallResult {
            toolCalls += ToolCall(nodeId, name, arguments)
            return WorkflowCallResult.Success(JsonValue.integer(5))
        }

        override suspend fun invokeAgent(nodeId: String, prompt: String): WorkflowCallResult =
            throw UnsupportedOperationException("agent not expected")
    }

    private data class ToolCall(val nodeId: String, val name: String, val arguments: JsonValue.Object)
}
