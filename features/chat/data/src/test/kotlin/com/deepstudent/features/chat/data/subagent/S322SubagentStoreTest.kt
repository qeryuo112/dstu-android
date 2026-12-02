package com.deepstudent.features.chat.data.subagent

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTreeLimits
import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentQuery
import com.deepstudent.features.chat.api.subagent.SubagentQuota
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentStatus
import com.deepstudent.features.chat.api.subagent.SubagentTask
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.features.chat.backend.subagent.SubagentOrchestrator
import com.deepstudent.features.chat.backend.subagent.SubagentOutcome
import com.deepstudent.features.chat.backend.subagent.SubagentStart
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.RuntimeEvent
import com.deepstudent.services.runtime.api.RuntimeExecution
import com.deepstudent.services.runtime.api.RuntimeOwnership
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.RuntimeTaskQuery
import com.deepstudent.services.runtime.api.TaskCursor
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission
import com.deepstudent.services.runtime.api.TaskTimes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class S322SubagentStoreTest {
    private val directory = Files.createTempDirectory("s322-sqlite-").toFile()
    private val repository = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { it.resolve("config/schema/final-lock.json").isFile }
    private val owner = SubagentOwner("ws-fixture", "sess_fixture_parent", RuntimeTaskGeneration(TaskId.parse("task-parent"), 1))
    private val parent =
        SubagentParent(owner, 0, ChatRunBudget("sess_fixture_root"), t0.plusSeconds(900), CorrelationId.parse("corr-fixture"))
    private val runtime = FixtureRuntime(owner)
    private val query = SubagentQuery(owner)

    @After fun cleanup() {
        directory.deleteRecursively()
    }

    @Test fun timeoutTakesTheMinimumAndCannotReportLateSuccess() = runTest {
        open().use { db ->
            val clock = WallClock { t0.plusMillis(testScheduler.currentTime) }
            var limit = 0L
            val orchestrator = SubagentOrchestrator(
                SqlSubagentStore(db),
                runtime,
                SubagentWorker {
                    limit = it.quota.timeoutMillis
                    try {
                        awaitCancellation()
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        "late success"
                    }
                },
                clock,
            )
            val job = async {
                orchestrator.run(runtime.context, parent.copy(deadline = t0.plusMillis(100)), listOf(request("timeout", timeout = 250)))
            }
            runCurrent()
            assertEquals(100L, limit)
            assertEquals(SubagentStatus.RUNNING, orchestrator.results(query).single().status)
            advanceTimeBy(99)
            assertFalse(job.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            val result = job.await().single()
            assertEquals(SubagentStatus.FAILED, result.status)
            assertEquals("worker_timeout", result.message)
            assertEquals("worker_timeout", JsonFields.string(checkNotNull(result.envelope), "error"))
            assertEquals(1L, outboxCount(db))
        }
    }

    @Test fun concurrentReplayDoesNotClaimOrSpendAnotherReservation() = runTest {
        open().use { db ->
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var invocations = 0
            val runner = SubagentOrchestrator(
                SqlSubagentStore(db),
                runtime,
                SubagentWorker {
                    invocations++
                    entered.complete(Unit)
                    finish.await()
                    "answer A"
                },
                WallClock { t0 },
            )
            val request = request("same")
            val first = async { runner.run(runtime.context, parent, listOf(request)) }
            entered.await()
            val reused = runner.run(runtime.context, parent, listOf(request)).single()
            assertEquals(SubagentStatus.RUNNING, reused.status)
            val conflict = runCatching {
                runner.run(runtime.context, parent, listOf(request.copy(kind = SubagentTask.FAIL)))
            }.exceptionOrNull()
            assertEquals("CONFLICT", (conflict as SubagentRejected).reason.name)
            val quotaConflict = runCatching {
                runner.run(runtime.context, parent, listOf(request.copy(quota = SubagentQuota(2uL, 0, 100))))
            }.exceptionOrNull()
            assertEquals("CONFLICT", (quotaConflict as SubagentRejected).reason.name)
            finish.complete(Unit)
            assertEquals(reused.run, first.await().single().run)
            assertEquals(1, invocations)
            assertEquals(1L, outboxCount(db))
        }
    }

    @Test fun interruptedRunIsOnlyRecoveredExplicitlyAndNeverCompleted() = runTest {
        val run = open().use { db ->
            val store = SqlSubagentStore(db)
            store.admit(parent, listOf(request("broken")), t0).single().run.also {
                assertEquals(SubagentStart.STARTED, store.start(owner, it.runId, t0))
            }
        }
        open().use { db ->
            val store = SqlSubagentStore(db)
            val runner = SubagentOrchestrator(store, runtime, SubagentWorker { error("must not resume") }, WallClock { t0 })
            assertEquals(SubagentStatus.RUNNING, runner.results(query).single().status)
            assertEquals(0, runner.recoverInterrupted(owner))
            runtime.state = RuntimeState.INTERRUPTED
            assertEquals(1, runner.recoverInterrupted(owner))
            assertEquals(0, runner.recoverInterrupted(owner))
            val result = runner.results(query).single()
            assertEquals(run, result.run)
            assertEquals(SubagentStatus.UNKNOWN, result.status)
            assertNull(result.envelope)
            assertFalse(store.finish(owner, run.runId, SubagentOutcome.Completed("late"), t0))
            assertNull(db.query("SELECT completed_at FROM subagent_task") { if (it.isNull(0)) null else it.text(0) }.single())
            assertEquals(SubagentDelivery.NOT_READY, runner.deliver(owner, run.runId))
            assertEquals(0L, outboxCount(db))
        }
    }

    @Test fun terminalEnvelopeKeepsExactly4000CodePointsAndDeliveryRollsBackOnFailure() = runTest {
        open().use { db ->
            val exact = "😀".repeat(3999) + "中"
            val store = SqlSubagentStore(db)
            val runner = SubagentOrchestrator(store, runtime, SubagentWorker { exact + "x" }, WallClock { t0 })
            val result = runner.run(runtime.context, parent, listOf(request("unicode"))).single()
            val run = result.run
            val expected = JsonValue.parseObject(
                """{"type":"agent_completion","workspace_id":"ws-fixture","agent_session_id":"${run.agentSessionId}","parent_session_id":"sess_fixture_parent","task_id":"${run.taskId.value}","run_id":"${run.runId}","correlation_id":"corr-fixture","status":"completed","final_output":"$exact","completed_at":"$t0"}""",
            )
            assertEquals(exact, result.message)
            assertEquals(expected, result.envelope)
            assertEquals(exact, db.query("SELECT result_summary FROM subagent_task") { it.text(0) }.single())
            assertTrue(store.cancel(owner, listOf(run.runId), t0.plusSeconds(1)).isEmpty())
            assertEquals(result, runner.results(query).single())
            db.execute(
                """CREATE TEMP TRIGGER fail_s322_consumption BEFORE UPDATE OF state ON completion_outbox
                BEGIN SELECT RAISE(ABORT, 'fixture failure'); END""",
            )
            assertTrue(runCatching { runner.deliver(owner, run.runId) }.isFailure)
            assertTrue(runner.inbox(query).isEmpty())
            assertEquals("pending", db.query("SELECT state FROM completion_outbox") { it.text(0) }.single())
            db.execute("DROP TRIGGER fail_s322_consumption")
            assertEquals(SubagentDelivery.DELIVERED, runner.deliver(owner, run.runId))
            assertEquals(SubagentDelivery.ALREADY_DELIVERED, runner.deliver(owner, run.runId))
            assertEquals(expected, runner.inbox(query).single().envelope)
        }
    }

    @Test fun overflowingReservationsAndExhaustedToolQuotaAreRejectedAtomically() = runTest {
        open().use { db ->
            val limit = ChatTreeLimits(maxToolCalls = 1uL, maxTokens = ULong.MAX_VALUE)
            val limited = parent.copy(budget = parent.budget.copy(treeLimits = limit))
            val runner = SubagentOrchestrator(SqlSubagentStore(db), runtime, SubagentWorker { error("must not start") }, WallClock { t0 })
            val maximum = request("max").copy(quota = SubagentQuota(ULong.MAX_VALUE, 0, 100))
            val tokens = runCatching { runner.run(runtime.context, limited, listOf(maximum, request("over"))) }.exceptionOrNull()
            assertEquals("TOKENS", (tokens as SubagentRejected).reason.name)
            val tooManyTools = request("tools").copy(quota = SubagentQuota(1uL, 2, 100))
            val tools = runCatching { runner.run(runtime.context, limited, listOf(tooManyTools)) }.exceptionOrNull()
            assertEquals("TOOL_CALLS", (tools as SubagentRejected).reason.name)
            assertEquals(0L, db.query("SELECT COUNT(*) FROM subagent_task") { it.long(0) }.single())
            assertEquals(0L, db.query("SELECT COUNT(*) FROM budget_snapshots") { it.long(0) }.single())
        }
    }

    private fun open(): SqlDatabase = DatabaseFactory.openShared(
        directory.resolve("chat_v2.db"),
        SharedDatabase.CHAT_V2,
        MigrationSource { repository.resolve(it).readBytes() },
    ).also { db ->
        db.execute(
            "INSERT OR IGNORE INTO workspace_index(workspace_id,creator_session_id,created_at,updated_at) VALUES (?,?,?,?)",
            listOf(owner.workspaceId, owner.sessionId, t0.toString(), t0.toString()).map(SqlValue::Text),
        )
    }

    private fun request(key: String, timeout: Long = 1_000L) =
        SubagentRequest(key, SubagentTask.ANSWER_A, "synthetic task", SubagentQuota(1uL, 0, timeout))

    private fun outboxCount(db: SqlDatabase) = db.query("SELECT COUNT(*) FROM completion_outbox") { it.long(0) }.single()

    private class FixtureRuntime(private val owner: SubagentOwner) : RuntimeTaskQuery {
        var state = RuntimeState.RUNNING
        val context = object : RuntimeTaskContext {
            override val taskId = owner.task.taskId
            override val generation = owner.task.generation
            override suspend fun checkpoint(value: JsonValue?) = error("not used")
            override suspend fun transition(state: RuntimeState) = error("not used")
            override suspend fun renewLease() = error("not used")
        }

        override suspend fun snapshot(taskId: TaskId) = if (taskId != owner.task.taskId) {
            null
        } else {
            RuntimeSnapshot(
                taskId,
                kind,
                state,
                TaskSubmission(kind, correlationId = CorrelationId.parse("corr-fixture")),
                RuntimeOwnership(owner.task.generation, 1, "fixture", t0.plusSeconds(3_600)),
                RuntimeExecution(null, false, null, null, null),
                TaskTimes(t0, t0),
                TaskCursor.ZERO,
            )
        }

        override suspend fun events(taskId: TaskId, after: TaskCursor): List<RuntimeEvent> = emptyList()
    }

    private companion object {
        val kind = TaskKind.parse("fixture.s322.parent")
        val t0 = Instant.parse("2026-01-01T00:00:00Z")
    }
}
