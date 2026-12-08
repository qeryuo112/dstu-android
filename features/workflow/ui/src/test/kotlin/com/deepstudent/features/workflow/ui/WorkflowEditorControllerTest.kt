package com.deepstudent.features.workflow.ui

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowPosition
import com.deepstudent.features.workflow.api.WorkflowStore
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class WorkflowEditorControllerTest {
    private val fixedNow = Instant.parse("2026-12-07T10:00:00Z")

    @Test
    fun newDraftSavesExactToolLiteralsAndReopens() = runTest {
        val fake = FakeWorkflowStore()
        val controller = WorkflowEditorController(fake, listOf("builtin-script_add"), now = { fixedNow })
        controller.refresh()
        assertTrue(controller.state.value.definitions.isEmpty())

        controller.newDraft()
        controller.rename("复习流程")
        val draft = requireNotNull(controller.state.value.editor)
        assertFalse(draft.enabled)
        assertTrue(draft.graph.nodes.any { (it.action as? WorkflowAction.Trigger)?.kind == WorkflowTrigger.MANUAL })
        val triggerId = draft.graph.nodes.single { it.action is WorkflowAction.Trigger }.id
        assertEquals("", controller.addTool("not-allowed", JsonValue.parseObject("""{"a":1}""")))
        assertEquals(1, controller.state.value.editor?.graph?.nodes?.size)

        val toolId = controller.addTool("builtin-script_add", JsonValue.parseObject("""{"a":2,"b":3}"""))
        controller.connect(triggerId, toolId)
        controller.save()

        assertEquals(null, controller.state.value.errorCode)
        val saved = fake.rows.values.single()
        assertEquals(1L, saved.revision)
        assertFalse(saved.draft.enabled)
        assertEquals("复习流程", saved.draft.name)
        val tool = saved.draft.graph.nodes.single { it.id == toolId }.action as WorkflowAction.Tool
        assertEquals("builtin-script_add", tool.name)
        assertEquals(JsonValue.integer(2), (tool.arguments.getValue("a") as WorkflowValue.Literal).value)
        assertEquals(JsonValue.integer(3), (tool.arguments.getValue("b") as WorkflowValue.Literal).value)
        assertEquals(listOf(WorkflowEdge(triggerId, toolId)), saved.draft.graph.edges)

        controller.refresh()
        assertEquals(saved.id, controller.state.value.definitions.single().id)
        controller.open(saved.id)
        val reopened = requireNotNull(controller.state.value.editor)
        assertEquals(saved.id, reopened.id)
        assertEquals(1L, reopened.revision)
        assertEquals(saved.draft.name, reopened.name)
        assertEquals(saved.draft.graph, reopened.graph)
    }

    @Test
    fun staleSaveKeepsDraftAndOnlyExplicitOpenShowsNewerRevision() = runTest {
        val fake = FakeWorkflowStore()
        val stored = fake.create(
            WorkflowDraft(
                "原稿",
                "说明",
                WorkflowGraph(
                    listOf(
                        WorkflowNode("node_trigger", "触发", WorkflowAction.Trigger(WorkflowTrigger.MANUAL), WorkflowPosition(0, 0)),
                        WorkflowNode(
                            "node_tool",
                            "工具",
                            WorkflowAction.Tool("builtin-script_add", mapOf("a" to WorkflowValue.Literal(JsonValue.integer(1)))),
                            WorkflowPosition(0, 0),
                        ),
                    ),
                    listOf(WorkflowEdge("node_trigger", "node_tool")),
                ),
                true,
            ),
            fixedNow,
        )
        val controller = WorkflowEditorController(fake, listOf("builtin-script_add"), now = { fixedNow })
        controller.refresh()
        controller.open(stored.id)
        assertEquals(1L, controller.state.value.editor?.revision)

        fake.replace(stored.id, stored.copy(revision = 2, draft = stored.draft.copy(name = "外部稿"), updatedAt = fixedNow.plusSeconds(30)))
        controller.rename("新稿")
        controller.save()

        assertEquals("WORKFLOW_VERSION_CONFLICT", controller.state.value.errorCode)
        val kept = requireNotNull(controller.state.value.editor)
        assertEquals("新稿", kept.name)
        assertEquals(stored.id, kept.id)
        assertEquals(1L, kept.revision)
        assertEquals("外部稿", fake.rows.getValue(stored.id).draft.name)
        assertEquals(2L, fake.rows.getValue(stored.id).revision)

        controller.refresh()
        assertEquals("新稿", controller.state.value.editor?.name)
        assertEquals(1L, controller.state.value.editor?.revision)

        controller.open(stored.id)
        assertEquals("外部稿", controller.state.value.editor?.name)
        assertEquals(2L, controller.state.value.editor?.revision)
    }

    private class FakeWorkflowStore : WorkflowStore {
        val rows = LinkedHashMap<String, WorkflowDefinition>()
        private var sequence = 0

        override suspend fun list(): List<WorkflowDefinition> = rows.values.toList()

        override suspend fun get(id: String): WorkflowDefinition? = rows[id]

        override suspend fun create(draft: WorkflowDraft, at: Instant): WorkflowDefinition {
            val definition = WorkflowDefinition("workflow_${++sequence}", 1L, draft, at, at)
            rows[definition.id] = definition
            return definition
        }

        override suspend fun update(id: String, expectedRevision: Long, draft: WorkflowDraft, at: Instant): WorkflowDefinition {
            val current = rows[id] ?: throw DstuException(DstuError.notFound("WORKFLOW_NOT_FOUND", "workflow not found"))
            if (current.revision != expectedRevision) {
                throw DstuException(DstuError.conflict("WORKFLOW_VERSION_CONFLICT", "workflow revision does not match"))
            }
            val updated = current.copy(revision = current.revision + 1, draft = draft, updatedAt = at)
            rows[id] = updated
            return updated
        }

        override suspend fun delete(id: String, expectedRevision: Long) {
            val current = rows[id] ?: throw DstuException(DstuError.notFound("WORKFLOW_NOT_FOUND", "workflow not found"))
            if (current.revision != expectedRevision) {
                throw DstuException(DstuError.conflict("WORKFLOW_VERSION_CONFLICT", "workflow revision does not match"))
            }
            rows.remove(id)
        }

        fun replace(id: String, definition: WorkflowDefinition) {
            rows[id] = definition
        }
    }
}
