package com.deepstudent.app.runtime.workflow

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.data.runs.SqlWorkflowRuns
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
import java.time.Instant

class S325WorkflowRuntimeA2Test {
    @Test
    fun systemCancelWithoutUserRequestBecomesInterrupted() = runBlocking {
        val fixture = S325WorkflowFixture(Files.createTempDirectory("s325-a2-system-").toFile())
        try {
            val definition = fixture.createDefinition()
            val created = fixture.runs.run(definition.id, definition.revision)
            val ticket = withTimeout(5_000) {
                fixture.broker.pending().first { it.isNotEmpty() }.single()
            }
            withTimeout(5_000) {
                fixture.controller.observeSnapshots(ticket.address.task.taskId)
                    .first { it?.state == RuntimeState.WAITING_APPROVAL }
            }

            fixture.stopRuntimeScope()
            val terminal = withTimeout(10_000) {
                fixture.controller.observeSnapshots(ticket.address.task.taskId)
                    .first { it?.state?.terminal == true && it.ownership.ownerId == null }
            }

            assertEquals(RuntimeState.INTERRUPTED, terminal!!.state)
            val reopened = SqlWorkflowRuns(fixture.workflowDb, fixture.store).readRun(created.id)!!
            assertEquals(WorkflowRunPhase.INTERRUPTED, reopened.phase)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun orphanedQueuedRunRecoversInterruptedWithoutReplay() = runBlocking {
        val fixture = S325WorkflowFixture(Files.createTempDirectory("s325-a2-orphan-").toFile())
        try {
            val definition = fixture.createDefinition()
            val created = fixture.runs.run(definition.id, definition.revision)
            // Simulate a process that died after enqueue: mark the run as if it had started.
            fixture.workflowDb.transaction {
                execute(
                    "UPDATE workflow_runs SET state='RUNNING', task_id='task_orphan', generation=1 WHERE id=?",
                    listOf(com.deepstudent.platform.database.SqlValue.Text(created.id)),
                )
            }
            val beforeTasks = fixture.ledger.recoverable(null, 100).size

            val reopened = SqlWorkflowRuns(fixture.workflowDb, fixture.store)
            assertTrue(reopened.recoverOrphans() >= 1)

            val row = reopened.readRun(created.id)!!
            assertEquals(WorkflowRunPhase.INTERRUPTED, row.phase)
            assertEquals(beforeTasks, fixture.ledger.recoverable(null, 100).size)
            assertEquals(null, reopened.findCompletion("task_orphan", 1))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun disabledAndStaleRevisionCreateNoRuntimeTask() = runBlocking {
        val fixture = S325WorkflowFixture(Files.createTempDirectory("s325-a2-stale-").toFile())
        try {
            val definition = fixture.createDefinition()
            fixture.store.update(
                definition.id,
                definition.revision,
                definition.draft.copy(enabled = false),
                Instant.now(),
            )
            val before = fixture.ledger.recoverable(null, 100).size
            var failed = false
            try {
                fixture.runs.run(definition.id, definition.revision + 1)
            } catch (_: Exception) {
                failed = true
            }
            assertTrue(failed)
            failed = false
            try {
                fixture.runs.run(definition.id, definition.revision)
            } catch (_: Exception) {
                failed = true
            }
            assertTrue(failed)
            assertEquals(before, fixture.ledger.recoverable(null, 100).size)
        } finally {
            fixture.close()
        }
    }
}
