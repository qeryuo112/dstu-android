package com.deepstudent.features.workflow.ui

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowComparison
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowPosition
import com.deepstudent.features.workflow.api.WorkflowStore
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class WorkflowEditorAdvancedTest {
    private val fixedNow = Instant.parse("2026-12-07T11:00:00Z")

    @Test
    fun removingOneRuleKeepsSiblingEdgeWithSameEndpoints() = runTest {
        val fake = FakeStore()
        val stored = fake.create(
            draftWithTypedGraph(
                edges = listOf(
                    WorkflowEdge("node_trigger", "node_tool", WorkflowEdgeRule.Default),
                    WorkflowEdge("node_trigger", "node_tool", WorkflowEdgeRule.OnError),
                ),
            ),
            fixedNow,
        )
        val controller = WorkflowEditorController(fake, TOOLS, now = { fixedNow })
        controller.refresh()
        controller.open(stored.id)

        controller.removeEdge(WorkflowEdge("node_trigger", "node_tool", WorkflowEdgeRule.OnError))
        controller.save()

        assertEquals(null, controller.state.value.errorCode)
        val saved = fake.rows.getValue(stored.id)
        assertEquals(listOf(WorkflowEdge("node_trigger", "node_tool", WorkflowEdgeRule.Default)), saved.draft.graph.edges)
    }

    @Test
    fun nodeDialogOpensForNewAndExistingNodesAndCancelClosesIt() = runTest {
        val fake = FakeStore()
        val stored = fake.create(draftWithTypedGraph(), fixedNow)
        val controller = WorkflowEditorController(fake, TOOLS, now = { fixedNow })
        controller.refresh()
        controller.open(stored.id)

        controller.editingNode(null)
        assertTrue(controller.state.value.nodeDialogOpen)
        assertNull(controller.state.value.editingNode)
        controller.cancelNodeEdit()
        assertFalse(controller.state.value.nodeDialogOpen)

        val existing = controller.state.value.editor!!.graph.nodes.first()
        controller.editingNode(existing)
        assertTrue(controller.state.value.nodeDialogOpen)
        assertEquals(existing, controller.state.value.editingNode)
        controller.commitNode(
            existing.id,
            NodeForm.from(existing).copy(identity = NodeForm.from(existing).identity.copy(name = "改名节点")),
        )
        assertFalse(controller.state.value.nodeDialogOpen)
        assertEquals("改名节点", controller.state.value.editor!!.graph.nodes.first { it.id == existing.id }.name)
    }

    @Test
    fun saveIoFailureKeepsDraftAndAllowsRetry() = runTest {
        val fake = FakeStore()
        val stored = fake.create(draftWithTypedGraph(), fixedNow)
        val controller = WorkflowEditorController(fake, TOOLS, now = { fixedNow })
        controller.refresh()
        controller.open(stored.id)

        controller.rename("保存失败稿")
        fake.failure = IllegalStateException("disk full")
        controller.save()

        assertEquals("WORKFLOW_IO_FAILED", controller.state.value.errorCode)
        assertFalse(controller.state.value.saving)
        assertEquals("保存失败稿", controller.state.value.editor?.name)
        assertEquals(stored.draft.name, fake.rows.getValue(stored.id).draft.name)

        fake.failure = null
        controller.save()
        assertEquals(null, controller.state.value.errorCode)
        assertEquals("保存失败稿", fake.rows.getValue(stored.id).draft.name)
        assertEquals(2L, fake.rows.getValue(stored.id).revision)
    }

    @Test
    fun savingBlocksEditsAndExitUntilCompletion() = runTest {
        val fake = FakeStore()
        val stored = fake.create(draftWithTypedGraph(), fixedNow)
        val controller = WorkflowEditorController(fake, TOOLS, now = { fixedNow })
        controller.refresh()
        controller.open(stored.id)

        val gate = CompletableDeferred<Unit>()
        fake.updateGate = gate
        controller.rename("提交中")
        val save = async { controller.save() }
        runCurrent()
        assertTrue(controller.state.value.saving)

        controller.rename("后编辑")
        controller.describe("后编辑说明")
        controller.closeEditor()
        assertEquals("提交中", controller.state.value.editor?.name)
        assertNotNull(controller.state.value.editor)

        gate.complete(Unit)
        save.await()
        assertFalse(controller.state.value.saving)
        assertEquals("提交中", controller.state.value.editor?.name)
        assertEquals("提交中", fake.rows.getValue(stored.id).draft.name)
    }

    @Test
    fun typedNodeEditingKeepsExistingValuesAndExactEdgeRules() = runTest {
        val fake = FakeStore()
        val stored = fake.create(draftWithTypedGraph(), fixedNow)
        val controller = WorkflowEditorController(fake, TOOLS, now = { fixedNow })
        controller.refresh()
        controller.open(stored.id)

        val edited = WorkflowAction.Tool(
            "builtin-script_add",
            mapOf(
                "static" to WorkflowValue.Literal(JsonValue.integer(7)),
                "ref" to WorkflowValue.NodeOutput("producer"),
            ),
        )
        controller.updateNode("node_tool", "工具改名", edited, WorkflowPosition(12, 34))
        controller.updateNode(
            "node_extract",
            "提取",
            WorkflowAction.Extract(
                WorkflowExtraction.Regex(WorkflowValue.NodeOutput("producer"), "(a)", 2, "兜底"),
            ),
            WorkflowPosition(56, 78),
        )
        val added = controller.addNode(
            "新工具",
            WorkflowAction.Tool("builtin-script_add", mapOf("x" to WorkflowValue.Literal(JsonValue.Null))),
            WorkflowPosition(3, 4),
        )
        assertTrue(added.startsWith("node_"))
        controller.connect("node_trigger", added, WorkflowEdgeRule.BooleanResult(false))
        controller.save()

        val saved = fake.rows.getValue(stored.id).draft.graph
        assertEquals(listOf("node_trigger", "node_producer", "node_tool", "node_extract", added), saved.nodes.map { it.id })
        val producer = saved.nodes.single { it.id == "node_producer" }.action as WorkflowAction.Tool
        assertEquals(JsonValue.integer(9007199254740993L), (producer.arguments.getValue("big") as WorkflowValue.Literal).value)
        val tool = saved.nodes.single { it.id == "node_tool" }.action as WorkflowAction.Tool
        assertEquals("builtin-script_add", tool.name)
        assertEquals(edited.arguments, tool.arguments)
        assertEquals(WorkflowPosition(12, 34), saved.nodes.single { it.id == "node_tool" }.position)
        val extract = saved.nodes.single { it.id == "node_extract" }.action as WorkflowAction.Extract
        assertEquals(WorkflowExtraction.Regex(WorkflowValue.NodeOutput("producer"), "(a)", 2, "兜底"), extract.operation)
        assertEquals(WorkflowEdge("node_producer", "node_tool", WorkflowEdgeRule.OnError), saved.edges[0])
        assertEquals(WorkflowEdge("node_trigger", added, WorkflowEdgeRule.BooleanResult(false)), saved.edges[1])
    }

    @Test
    fun rejectedCycleStaysInDraftAndOriginalRowIsUntouched() = runTest {
        val fake = FakeStore()
        val stored = fake.create(draftWithTypedGraph(), fixedNow)
        val controller = WorkflowEditorController(fake, TOOLS, now = { fixedNow })
        controller.refresh()
        controller.open(stored.id)

        fake.rejectNextUpdate = true
        controller.connect("node_tool", "node_producer", WorkflowEdgeRule.Default)
        controller.save()

        assertEquals("WORKFLOW_INVALID", controller.state.value.errorCode)
        val draft = requireNotNull(controller.state.value.editor)
        assertTrue(WorkflowEdge("node_tool", "node_producer") in draft.graph.edges)
        assertEquals(1L, fake.rows.getValue(stored.id).revision)
        assertEquals(stored.draft.graph, fake.rows.getValue(stored.id).draft.graph)

        controller.removeEdge(WorkflowEdge("node_tool", "node_producer"))
        controller.save()
        assertEquals(null, controller.state.value.errorCode)
        assertEquals(2L, fake.rows.getValue(stored.id).revision)
        assertFalse(WorkflowEdge("node_tool", "node_producer") in fake.rows.getValue(stored.id).draft.graph.edges)
    }

    private fun draftWithTypedGraph(
        edges: List<WorkflowEdge> = listOf(WorkflowEdge("node_producer", "node_tool", WorkflowEdgeRule.OnError)),
    ) = WorkflowDraft(
        "类型稿",
        "说明",
        WorkflowGraph(
            nodes = listOf(
                WorkflowNode("node_trigger", "触发", WorkflowAction.Trigger(WorkflowTrigger.MANUAL), WorkflowPosition(0, 0)),
                WorkflowNode(
                    "node_producer",
                    "来源",
                    WorkflowAction.Tool(
                        "builtin-script_add",
                        mapOf("big" to WorkflowValue.Literal(JsonValue.integer(9007199254740993L))),
                    ),
                    WorkflowPosition(10, 0),
                ),
                WorkflowNode(
                    "node_tool",
                    "工具",
                    WorkflowAction.Tool(
                        "builtin-script_add",
                        mapOf(
                            "static" to WorkflowValue.Literal(JsonValue.integer(7)),
                            "ref" to WorkflowValue.NodeOutput("producer"),
                        ),
                    ),
                    WorkflowPosition(20, 0),
                ),
                WorkflowNode(
                    "node_extract",
                    "提取",
                    WorkflowAction.Extract(
                        WorkflowExtraction.Regex(WorkflowValue.NodeOutput("producer"), "(a)", 1, "兜底"),
                    ),
                    WorkflowPosition(30, 0),
                ),
            ),
            edges = edges,
        ),
        true,
    )

    private class FakeStore : WorkflowStore {
        val rows = LinkedHashMap<String, WorkflowDefinition>()
        var failure: Throwable? = null
        var updateGate: CompletableDeferred<Unit>? = null
        var rejectNextUpdate = false
        private var sequence = 0

        override suspend fun list(): List<WorkflowDefinition> = rows.values.toList()

        override suspend fun get(id: String): WorkflowDefinition? = rows[id]

        override suspend fun create(draft: WorkflowDraft, at: Instant): WorkflowDefinition {
            val definition = WorkflowDefinition("workflow_${++sequence}", 1L, draft, at, at)
            rows[definition.id] = definition
            return definition
        }

        override suspend fun update(id: String, expectedRevision: Long, draft: WorkflowDraft, at: Instant): WorkflowDefinition {
            updateGate?.await()
            failure?.let { throw it }
            if (rejectNextUpdate) {
                rejectNextUpdate = false
                throw DstuException(DstuError("WORKFLOW_INVALID", com.deepstudent.core.common.error.DstuErrorKind.VALIDATION, "bad"))
            }
            val current = rows.getValue(id)
            check(current.revision == expectedRevision)
            val updated = current.copy(revision = current.revision + 1, draft = draft, updatedAt = at)
            rows[id] = updated
            return updated
        }

        override suspend fun delete(id: String, expectedRevision: Long) = Unit
    }

    private companion object {
        val TOOLS = listOf("builtin-script_add")
    }
}
