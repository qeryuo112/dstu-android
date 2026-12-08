package com.deepstudent.features.workflow.ui

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowOperations
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowRunRecord
import com.deepstudent.features.workflow.api.WorkflowRunTimes
import com.deepstudent.features.workflow.api.WorkflowStore
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class WorkflowRunUiControllerTest {
    private val now = Instant.parse("2026-12-08T00:00:00Z")

    @Test
    fun enabledRevisionRunShowsApprovalThenSuccessAndKeepsHistory() = runTest {
        val older = record("run_old", WorkflowRunPhase.SUCCESS)
        val waiting = record("run_7", WorkflowRunPhase.WAITING_APPROVAL, mapOf("add" to WorkflowNodeState.Running))
        val success = record("run_7", WorkflowRunPhase.SUCCESS, mapOf("add" to WorkflowNodeState.Succeeded(JsonValue.integer(5))))
        val operations = FakeOperations(historyRows = mutableListOf(older))
        operations.runResult = { _, _ -> waiting }
        operations.observeFlow = { flowOf(success) }
        val controller = WorkflowRunUiController(operations)

        controller.refresh("workflow_review")
        assertEquals(listOf(older), controller.state.value.history)

        controller.start(definition())
        assertEquals(listOf("workflow_review" to 2L), operations.runs)
        assertEquals(WorkflowRunPhase.WAITING_APPROVAL, controller.state.value.run?.phase)
        assertTrue(controller.state.value.history.any { it.id == "run_old" })

        controller.watch("run_7")
        val run = controller.state.value.run!!
        assertEquals(WorkflowRunPhase.SUCCESS, run.phase)
        assertEquals(WorkflowNodeState.Succeeded(JsonValue.integer(5)), run.nodeStates["add"])
        assertEquals(listOf("run_7", "run_old"), controller.state.value.history.map { it.id })
        assertTrue(operations.cancelled.isEmpty())
    }

    @Test
    fun failureKeepsHistoryAndDisabledOrForeignGraphIsNotRun() = runTest {
        val older = record("run_old", WorkflowRunPhase.SUCCESS)
        val operations = FakeOperations(historyRows = mutableListOf(older))
        operations.failure = IllegalStateException("boom")
        val controller = WorkflowRunUiController(operations)
        controller.refresh("workflow_review")

        controller.start(definition())
        assertEquals("WORKFLOW_IO_FAILED", controller.state.value.errorCode)
        assertEquals(listOf(older), controller.state.value.history)
        assertEquals(1, operations.runs.size)
        assertEquals(false, controller.state.value.busy)

        operations.failure = null
        operations.runResult = { _, _ -> record("run_8", WorkflowRunPhase.RUNNING) }
        controller.start(definition())
        assertEquals(2, operations.runs.size)
        assertNull(controller.state.value.errorCode)
        assertEquals(WorkflowRunPhase.RUNNING, controller.state.value.run?.phase)

        controller.start(definition(enabled = false))
        assertEquals(2, operations.runs.size)
        assertEquals("WORKFLOW_RUN_DISABLED", controller.state.value.errorCode)

        controller.start(definition(id = "workflow_other"))
        assertEquals(2, operations.runs.size)
    }

    @Test
    fun explicitCancelSendsOnlyItsRunIdAndUnsubscribeDoesNotCancel() = runTest {
        val running = record("run_7", WorkflowRunPhase.RUNNING)
        val operations = FakeOperations()
        operations.observeFlow = { MutableStateFlow<WorkflowRunRecord?>(running) }
        val controller = WorkflowRunUiController(operations)
        controller.refresh("workflow_review")

        val watcher = launch { controller.watch("run_7") }
        runCurrent()
        assertEquals(WorkflowRunPhase.RUNNING, controller.state.value.run?.phase)
        watcher.cancel()
        watcher.join()
        assertTrue(operations.cancelled.isEmpty())

        controller.cancel("run_7")
        assertEquals(listOf("run_7"), operations.cancelled)
    }

    @Test
    fun boundedValueCapsLongOutputWithoutDroppingShortText() = runTest {
        assertEquals("\"hi\"", boundedValue(JsonValue.text("hi")))
        val long = boundedValue(JsonValue.text("x".repeat(500)))
        assertEquals(MAX_VISIBLE_CHARS + 1, long.length)
        assertTrue(long.endsWith("…"))
        assertEquals("5", boundedValue(JsonValue.integer(5)))
    }

    @Test
    fun terminalPhasesAreNotCancelableAndNonTerminalAre() = runTest {
        val terminal = listOf(
            WorkflowRunPhase.SUCCESS,
            WorkflowRunPhase.FAILED,
            WorkflowRunPhase.CANCELLED,
            WorkflowRunPhase.INTERRUPTED,
        )
        terminal.forEach { assertTrue(it.isTerminal()) }
        listOf(WorkflowRunPhase.QUEUED, WorkflowRunPhase.RUNNING, WorkflowRunPhase.WAITING_APPROVAL)
            .forEach { assertEquals(false, it.isTerminal()) }
    }

    private fun definition(id: String = "workflow_review", revision: Long = 2, enabled: Boolean = true) = WorkflowDefinition(
        id = id,
        revision = revision,
        draft = WorkflowDraft("复习", "说明", graph(), enabled),
        createdAt = now,
        updatedAt = now,
    )

    private fun graph() = WorkflowGraph(
        nodes = listOf(
            WorkflowNode("manual", "manual", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
            WorkflowNode(
                "add",
                "add",
                WorkflowAction.Tool("builtin-script_add", mapOf("a" to WorkflowValue.Literal(JsonValue.integer(2)))),
            ),
        ),
        edges = listOf(WorkflowEdge("manual", "add")),
    )

    private fun record(id: String, phase: WorkflowRunPhase, nodes: Map<String, WorkflowNodeState> = emptyMap()) = WorkflowRunRecord(
        id = id,
        workflowId = "workflow_review",
        revision = 2,
        phase = phase,
        nodeStates = nodes,
        times = WorkflowRunTimes(now, if (phase in TERMINAL) now else null),
    )

    private class FakeOperations(historyRows: MutableList<WorkflowRunRecord> = mutableListOf()) : WorkflowOperations {
        val runs = mutableListOf<Pair<String, Long>>()
        val cancelled = mutableListOf<String>()
        val historyRows = historyRows
        var runResult: (String, Long) -> WorkflowRunRecord = { _, _ -> error("run not configured") }
        var observeFlow: (String) -> Flow<WorkflowRunRecord?> = { flowOf(null) }
        var failure: Throwable? = null

        override val definitions: WorkflowStore = FakeStore()

        override fun tools(): List<String> = listOf("builtin-script_add")

        override suspend fun run(workflowId: String, revision: Long): WorkflowRunRecord {
            runs += workflowId to revision
            failure?.let { throw it }
            return runResult(workflowId, revision)
        }

        override suspend fun cancel(runId: String): Boolean {
            cancelled += runId
            return true
        }

        override suspend fun history(workflowId: String): List<WorkflowRunRecord> = historyRows.toList()

        override fun observe(runId: String): Flow<WorkflowRunRecord?> = observeFlow(runId)
    }

    private class FakeStore : WorkflowStore {
        private val rows = LinkedHashMap<String, WorkflowDefinition>()

        override suspend fun list(): List<WorkflowDefinition> = rows.values.toList()

        override suspend fun get(id: String): WorkflowDefinition? = rows[id]

        override suspend fun create(draft: WorkflowDraft, at: Instant): WorkflowDefinition = error("not used")

        override suspend fun update(id: String, expectedRevision: Long, draft: WorkflowDraft, at: Instant): WorkflowDefinition =
            error("not used")

        override suspend fun delete(id: String, expectedRevision: Long) = error("not used")
    }

    private companion object {
        const val MAX_VISIBLE_CHARS = 200
        val TERMINAL = setOf(
            WorkflowRunPhase.SUCCESS,
            WorkflowRunPhase.FAILED,
            WorkflowRunPhase.CANCELLED,
            WorkflowRunPhase.INTERRUPTED,
        )
    }
}
