package com.deepstudent.features.chat.data.subagent

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.subagent.SubagentDenial
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentQuery
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.api.subagent.SubagentStatus
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.features.chat.backend.subagent.SubagentOrchestrator
import com.deepstudent.features.chat.backend.subagent.SubagentOutcome
import com.deepstudent.features.chat.backend.subagent.SubagentStart
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class S322SubagentWorkspaceTest {
    @Test fun trustedBindIsTransactionalAndIdempotentAcrossReopen() {
        val session = "sess_s322_selected"
        val workspace = s322ExpectedWorkspaceId(session)
        val expected = SubagentWorkspaceBinding(workspace, session, 0)
        val at = S322_STORAGE_T0.plusSeconds(1)
        S322SubagentWorkspaceFixture().use { fixture ->
            val after = fixture.open().use { db ->
                db.s322Session(session, metadata = """{"kept":"metadata"}""")
                val store = SqlSubagentStore(db)
                val before = db.s322Snapshot()
                assertNull(store.boundWorkspace(session))
                assertEquals(before, db.s322Snapshot())
                val binding = store.bindSelectedWorkspace(session, at)
                val now = db.s322Snapshot()
                assertEquals(
                    listOf(Triple("workspace_index", workspace, "INSERT"), Triple("chat_v2_sessions", session, "UPDATE")),
                    now.changes.drop(before.changes.size),
                )
                assertEquals(
                    listOf(listOf(workspace, session, "active", at.toString(), at.toString())),
                    db.query(
                        "SELECT workspace_id,creator_session_id,status,created_at,updated_at FROM workspace_index",
                    ) { row -> (0..4).map(row::text) },
                )
                assertEquals(
                    listOf(listOf(workspace, at.toString(), """{"kept":"metadata"}""")),
                    db.query(
                        "SELECT workspace_id,updated_at,metadata_json FROM chat_v2_sessions",
                    ) { row -> (0..2).map(row::text) },
                )
                assertEquals(expected, binding)
                assertEquals(binding, store.boundWorkspace(session))
                assertEquals(binding, store.bindSelectedWorkspace(session, at.plusSeconds(1)))
                assertEquals(now, db.s322Snapshot())
                assertEquals(List(4) { 0L }, db.s322RunCounts())
                now
            }
            fixture.open().use { db ->
                val store = SqlSubagentStore(db)
                assertEquals(0, db.migrationReport?.appliedCount)
                assertEquals(expected, store.boundWorkspace(session))
                assertEquals(expected, store.bindSelectedWorkspace(session, at.plusSeconds(2)))
                assertEquals(after, db.s322Snapshot())
                assertEquals(List(4) { 0L }, db.s322RunCounts())
            }
        }
    }

    @Test fun missingTombstonedForeignOrInvalidDepthNeverChangesRows() = runTest {
        S322SubagentWorkspaceFixture().use { fixture ->
            fixture.open().use { db ->
                val denied = db.seedDeniedSessions()
                val depth = SubagentLimits.MAX_DEPTH
                val bound = SubagentWorkspaceBinding("ws_s322_full_depth", "sess_s322_full_depth", depth)
                db.s322Workspace(bound.workspaceId, bound.sessionId)
                db.s322Session(bound.sessionId, bound.workspaceId, """{"subagent_depth":$depth}""")
                val store = SqlSubagentStore(db)
                val before = db.s322Snapshot()
                for (session in denied) {
                    val failure = assertThrows(SubagentRejected::class.java) { store.bindSelectedWorkspace(session, S322_STORAGE_T0) }
                    assertEquals(session, SubagentDenial.PARENT, failure.reason)
                    val lookup = runCatching { store.boundWorkspace(session) }
                    assertNull(lookup.getOrNull())
                    lookup.exceptionOrNull()?.let { assertEquals(SubagentDenial.PARENT, (it as? SubagentRejected)?.reason) }
                }
                assertEquals(bound, store.boundWorkspace(bound.sessionId))
                val owner = SubagentOwner(bound.workspaceId, bound.sessionId, generation("max-depth"))
                val runtime = S322WorkspaceFence(owner)
                val worker = SubagentWorker { throw AssertionError("max-depth parent ran work") }
                val orchestrator = SubagentOrchestrator(store, runtime, worker, WallClock { S322_STORAGE_T0 })
                val rejection = runCatching {
                    orchestrator.run(runtime.context, s322Parent(owner, bound.depth), listOf(s322RecoveryRequest("invalid-depth")))
                }.exceptionOrNull() as? SubagentRejected
                assertEquals(SubagentDenial.DEPTH, rejection?.reason)
                assertEquals(before, db.s322Snapshot())
                assertEquals(List(4) { 0L }, db.s322RunCounts())
            }
        }
    }

    @Test fun recoveryEnumeratesOnlyItsLocalTaskGeneration() {
        val owner = SubagentOwner("ws_s322_recovery", "sess_s322_recovery", generation("recovery"))
        val other = owner.copy(task = generation("other"))
        val remoteId = "s322-shared-only-task"
        val now = S322_STORAGE_T0.plusSeconds(1)
        S322SubagentWorkspaceFixture().use { fixture ->
            val completed = fixture.open().use { db ->
                db.s322Workspace(owner.workspaceId, owner.sessionId)
                db.s322Session(owner.sessionId, owner.workspaceId)
                val store = SqlSubagentStore(db)
                val (running, _, done) = store.admit(
                    s322Parent(owner),
                    listOf("running", "pending", "done").map(::s322RecoveryRequest),
                    S322_STORAGE_T0,
                ).map { it.run }
                assertEquals(SubagentStart.STARTED, store.start(owner, running.runId, S322_STORAGE_T0))
                assertEquals(SubagentStart.STARTED, store.start(owner, done.runId, S322_STORAGE_T0))
                assertTrue(store.finish(owner, done.runId, SubagentOutcome.Completed("completed fixture"), S322_STORAGE_T0))
                val second = store.admit(s322Parent(other), listOf(s322RecoveryRequest("other")), S322_STORAGE_T0).single().run
                assertEquals(SubagentStart.STARTED, store.start(other, second.runId, S322_STORAGE_T0))
                db.s322SharedOnlyRun(remoteId, owner.workspaceId)
                checkNotNull(store.result(owner, done.runId))
            }
            fixture.open().use { db ->
                val store = SqlSubagentStore(db)
                val sameWorkspace = store.results(SubagentQuery(other)).single()
                val before = db.s322RunRows()
                assertEquals(listOf(owner), store.localActiveOwners(owner.task))
                assertEquals(emptyList<SubagentOwner>(), store.localActiveOwners(owner.task.copy(generation = owner.task.generation + 1)))
                assertEquals(emptyList<SubagentOwner>(), store.localActiveOwners(generation(remoteId)))
                assertEquals(before, db.s322RunRows())
                assertEquals(2, store.recoverInterrupted(owner, now))
                val results = store.results(SubagentQuery(owner)).associateBy { it.run.requestKey }
                assertEquals(SubagentStatus.UNKNOWN, results.getValue("running").status)
                assertNull(results.getValue("running").envelope)
                assertEquals(SubagentStatus.CANCELLED, results.getValue("pending").status)
                assertEquals(completed, results.getValue("done"))
                val after = db.s322RunRows()
                for (id in listOf(sameWorkspace.run.taskId.value, remoteId, completed.run.taskId.value)) {
                    assertEquals(before.getValue(id), after.getValue(id))
                }
                assertEquals(sameWorkspace, store.results(SubagentQuery(other)).single())
                assertEquals(emptyList<SubagentOwner>(), store.localActiveOwners(owner.task))
                assertEquals(listOf(other), store.localActiveOwners(other.task))
                for (key in listOf("running", "pending")) {
                    val run = results.getValue(key).run
                    assertEquals(SubagentStart.CLOSED, store.start(owner, run.runId, now))
                    assertFalse(store.finish(owner, run.runId, SubagentOutcome.Completed("late"), now))
                }
                assertEquals(0, store.recoverInterrupted(owner, now.plusSeconds(1)))
                assertEquals(after, db.s322RunRows())
                assertEquals(listOf(5L, 2L, 4L, 2L), db.s322RunCounts())
            }
        }
    }

    private fun SqlDatabase.seedDeniedSessions(): List<String> {
        s322Session("sess_s322_soft_deleted", deletedAt = S322_STORAGE_T0)
        s322Session("sess_s322_archived", status = "archived")
        s322Workspace("ws_s322_foreign", "sess_s322_other")
        s322Session("sess_s322_foreign", "ws_s322_foreign")
        s322Workspace("ws_s322_inactive", "sess_s322_inactive", "archived")
        s322Session("sess_s322_inactive", "ws_s322_inactive")
        s322Workspace("ws_s322_tombstone", "sess_s322_tombstone", deletedAt = S322_STORAGE_T0)
        s322Session("sess_s322_tombstone", "ws_s322_tombstone")
        s322Workspace(s322ExpectedWorkspaceId("sess_s322_collision"), "sess_s322_other")
        s322Session("sess_s322_collision")
        val invalid = mapOf(
            "sess_s322_bad_json" to "{broken",
            "sess_s322_depth_string" to """{"subagent_depth":"1"}""",
            "sess_s322_depth_fraction" to """{"subagent_depth":1.5}""",
            "sess_s322_depth_limit" to """{"subagent_depth":${SubagentLimits.MAX_DEPTH + 1}}""",
        )
        invalid.forEach { (session, metadata) -> s322Session(session, metadata = metadata) }
        s322Session("agent_s322_no_depth", mode = "subagent")
        s322Session("subagent_s322_no_depth", metadata = "{}", mode = "subagent")
        return listOf(
            "sess_s322_missing", "sess_s322_soft_deleted", "sess_s322_archived", "sess_s322_foreign", "sess_s322_inactive",
            "sess_s322_tombstone", "sess_s322_collision", "agent_s322_no_depth", "subagent_s322_no_depth",
        ) + invalid.keys
    }

    private fun generation(id: String) = RuntimeTaskGeneration(TaskId.parse(id), 7L)
}
