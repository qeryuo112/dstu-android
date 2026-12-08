package com.deepstudent.app.runtime.workflow

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.data.runs.SqlWorkflowRuns
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class S325WorkflowRuntimeTest {
    @Test
    fun manualAddRunsOnlyAfterBrokerApproval() = runBlocking {
        val fixture = S325WorkflowFixture(Files.createTempDirectory("s325-workflow-").toFile())
        try {
            val definition = fixture.createDefinition()
            val created = fixture.runs.run(definition.id, definition.revision)
            assertEquals(WorkflowRunPhase.QUEUED, created.phase)
            assertNotNull(created.taskId)

            val ticket = withTimeout(5_000) {
                fixture.broker.pending().first { it.isNotEmpty() }.single()
            }
            val task = ticket.address.task
            val waiting = withTimeout(5_000) {
                fixture.controller.observeSnapshots(task.taskId).first { it?.state == RuntimeState.WAITING_APPROVAL }
            }
            assertEquals(RuntimeState.WAITING_APPROVAL, waiting!!.state)

            val before = fixture.runs.readRun(created.id)
            assertNotNull(before)
            assertTrue(before!!.phase != WorkflowRunPhase.SUCCESS)
            assertTrue(before.nodeStates["add"] !is WorkflowNodeState.Succeeded)

            assertTrue(fixture.broker.decide(ticket.address, true))
            val terminal = withTimeout(10_000) {
                fixture.controller.observeSnapshots(task.taskId)
                    .first { it?.state?.terminal == true && it.ownership.ownerId == null }
            }
            assertEquals(RuntimeState.COMPLETED, terminal!!.state)

            val finished = fixture.runs.readRun(created.id)
            assertNotNull(finished)
            assertEquals(WorkflowRunPhase.SUCCESS, finished!!.phase)
            val add = finished.nodeStates["add"]
            assertTrue(add is WorkflowNodeState.Succeeded)
            assertEquals(
                JsonValue.obj("sum" to JsonValue.integer(5)),
                (add as WorkflowNodeState.Succeeded).value,
            )
            val echo = finished.nodeStates["echo"]
            assertTrue(echo is WorkflowNodeState.Succeeded)
            assertEquals(JsonValue.text("sum={\"sum\":5}"), (echo as WorkflowNodeState.Succeeded).value)

            val reopened = SqlWorkflowRuns(fixture.workflowDb, fixture.store)
            val history = reopened.history(definition.id)
            assertEquals(1, history.size)
            assertEquals(WorkflowRunPhase.SUCCESS, history.single().phase)
            assertEquals(3, history.single().nodeStates.size)

            assertEquals(RuntimeApprovalState.APPROVED, fixture.approvals(task).single { it.id == ticket.address.id }.state)
            assertFalse(fixture.broker.decide(ticket.address, true))
            assertNotNull(fixture.runs.findCompletion(task.taskId.value, task.generation))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun deniedApprovalFailsWithoutDownstream() = runBlocking {
        val fixture = S325WorkflowFixture(Files.createTempDirectory("s325-workflow-deny-").toFile())
        try {
            val definition = fixture.createDefinition()
            val created = fixture.runs.run(definition.id, definition.revision)
            val ticket = withTimeout(5_000) {
                fixture.broker.pending().first { it.isNotEmpty() }.single()
            }
            assertTrue(fixture.broker.decide(ticket.address, false))
            val terminal = withTimeout(10_000) {
                fixture.controller.observeSnapshots(ticket.address.task.taskId)
                    .first { it?.state?.terminal == true && it.ownership.ownerId == null }
            }
            assertEquals(RuntimeState.FAILED, terminal!!.state)
            val finished = fixture.runs.readRun(created.id)!!
            assertEquals(WorkflowRunPhase.FAILED, finished.phase)
            assertTrue(finished.nodeStates["add"] is WorkflowNodeState.Failed)
            assertTrue(finished.nodeStates["echo"] is WorkflowNodeState.Skipped)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cancelWhileWaitingApprovalSettlesCancelled() = runBlocking {
        val fixture = S325WorkflowFixture(Files.createTempDirectory("s325-workflow-cancel-").toFile())
        try {
            val definition = fixture.createDefinition()
            val created = fixture.runs.run(definition.id, definition.revision)
            val ticket = withTimeout(5_000) {
                fixture.broker.pending().first { it.isNotEmpty() }.single()
            }
            assertTrue(fixture.runs.cancel(created.id))
            val terminal = withTimeout(10_000) {
                fixture.controller.observeSnapshots(ticket.address.task.taskId)
                    .first { it?.state?.terminal == true && it.ownership.ownerId == null }
            }
            assertEquals(RuntimeState.CANCELLED, terminal!!.state)
            val reopened = SqlWorkflowRuns(fixture.workflowDb, fixture.store).readRun(created.id)!!
            assertEquals(WorkflowRunPhase.CANCELLED, reopened.phase)
            assertFalse(fixture.broker.decide(ticket.address, true))
        } finally {
            fixture.close()
        }
    }

    private suspend fun S325WorkflowFixture.approvals(task: com.deepstudent.services.runtime.api.RuntimeTaskGeneration) =
        ledger.approvals(task, null, 50)
}
