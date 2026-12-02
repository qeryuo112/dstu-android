package com.deepstudent.app.runtime.subagent

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTreeLimits
import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentQuery
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.api.subagent.SubagentResult
import com.deepstudent.features.chat.api.subagent.SubagentStatus
import com.deepstudent.features.chat.api.subagent.SubagentTask
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class S322SubagentLifecycleDeviceTest {
    @Before fun isolatedApplicationUid() {
        assertEquals("com.deepstudent.app.s2device", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
        assertTrue(Process.myUid() >= 10_000)
    }

    @Test fun separateChildrenCompleteAndFailThenDeliverOnce(): Unit = runBlocking {
        withS322Fixture {
            val entered = Channel<SubagentTask>(2)
            val release = CompletableDeferred<Unit>()
            val replies = CompletableDeferred<List<SubagentResult>>()
            val replay = CompletableDeferred<Unit>()
            val repeated = CompletableDeferred<List<SubagentResult>>()
            val count = AtomicInteger()
            val worker = SubagentWorker { work ->
                count.incrementAndGet()
                entered.send(work.kind)
                release.await()
                if (work.kind == SubagentTask.FAIL) error("synthetic failure, not a result or log message")
                "answer A"
            }
            val requests = listOf(s322Request("a", SubagentTask.ANSWER_A), s322Request("b", SubagentTask.FAIL))
            val parent = start { context, parent ->
                replies.complete(engine(worker).run(context, parent, requests))
                replay.await()
                repeated.complete(engine(worker).run(context, parent, requests))
            }
            try {
                assertEquals(setOf(SubagentTask.ANSWER_A, SubagentTask.FAIL), setOf(entered.receive(), entered.receive()))
                assertEquals(listOf("running", "running"), taskStates().values.sorted())
                release.complete(Unit)
                val (success, failure) = replies.await()
                assertResults(success, failure, parent.owner.sessionId)
                assertEquals(mapOf(success.run.taskId.value to "completed", failure.run.taskId.value to "failed"), taskStates())
                val envelopes = outbox()
                assertEquals(listOf("pending", "pending"), envelopes.map { it.state })
                assertEquals(
                    listOf(success, failure).associate { it.run.runId to it.envelope },
                    envelopes.associate {
                        it.runId to
                            JsonValue.parseObject(it.payload)
                    },
                )
                reopen()
                assertEquals(0, chat.migrationReport?.appliedCount)
                val engine = engine(worker)
                val owner = parent.owner
                val runId = success.run.runId
                val wrongTask = owner.copy(task = owner.task.copy(taskId = TaskId.parse("wrong-task")))
                assertEquals(SubagentDelivery.REJECTED, engine.deliver(wrongTask, runId))
                assertEquals(SubagentDelivery.REJECTED, engine.deliver(owner.copy(sessionId = "sess_wrong"), runId))
                assertEquals(
                    SubagentDelivery.REJECTED,
                    engine.deliver(
                        owner.copy(
                            task = owner.task.copy(
                                generation =
                                owner.task.generation + 1,
                            ),
                        ),
                        runId,
                    ),
                )
                assertEquals(envelopes, outbox())
                val deliveries = coroutineScope {
                    val one = async(Dispatchers.IO) { engine.deliver(owner, runId) }
                    val two = async(Dispatchers.IO) { engine.deliver(owner, runId) }
                    setOf(one.await(), two.await())
                }
                assertEquals(setOf(SubagentDelivery.DELIVERED, SubagentDelivery.ALREADY_DELIVERED), deliveries)
                assertEquals(listOf(success), engine.inbox(SubagentQuery(owner)))
                assertEquals("pending", outbox().single { it.runId == failure.run.runId }.state)
                replay.complete(Unit)
                assertEquals(listOf(success, failure), repeated.await())
                assertEquals(RuntimeState.COMPLETED, terminal().state)
                assertEquals(2, count.get())
                reopen()
                val reopened = engine(worker)
                assertEquals(SubagentDelivery.ALREADY_DELIVERED, reopened.deliver(owner, runId))
                assertEquals(listOf(success), reopened.inbox(SubagentQuery(owner)))
                assertEquals(1L, outbox().single { it.runId == runId }.attempts)
                assertEquals(SubagentDelivery.DELIVERED, reopened.deliver(owner, failure.run.runId))
                val firstPage = reopened.inbox(SubagentQuery(owner, limit = 1)).single()
                val secondPage = reopened.inbox(SubagentQuery(owner, afterRunId = firstPage.run.runId)).single()
                assertEquals(setOf(success, failure), setOf(firstPage, secondPage))
                assertNotEquals(firstPage.run.runId, secondPage.run.runId)
            } finally {
                release.complete(Unit)
                replay.complete(Unit)
            }
        }
    }

    @Test fun parentCancellationWaitsForChildrenAndDoesNotRunQueuedWork(): Unit = runBlocking {
        withS322Fixture {
            val entered = Channel<String>(3)
            val finishing = Channel<String>(2)
            val cleanupGate = CompletableDeferred<Unit>()
            val stopped = ConcurrentLinkedQueue<String>()
            val worker = SubagentWorker { work ->
                val key = work.run.requestKey
                entered.send(key)
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    "late answer must not win cancellation"
                } finally {
                    withContext(NonCancellable) {
                        finishing.send(key)
                        cleanupGate.await()
                        stopped.add(key)
                        Unit
                    }
                }
            }
            val requests = listOf("a", "b", "c").map { s322Request(it, SubagentTask.WAIT) }
            val parent = start { context, parent -> engine(worker).run(context, parent, requests) }
            try {
                val running = setOf(entered.receive(), entered.receive())
                val engine = engine(worker)
                val query = SubagentQuery(parent.owner)
                val states = engine.results(query).associate { it.run.requestKey to it.status }
                assertEquals(3, states.size)
                assertEquals(running, states.filterValues { it == SubagentStatus.RUNNING }.keys)
                assertEquals(1, states.count { it.value == SubagentStatus.PENDING })
                assertEquals(
                    RuntimeCancelResult.Requested(parent.owner.task.taskId),
                    runtime.cancelIfGeneration(parent.owner.task.taskId, parent.owner.task.generation),
                )
                assertEquals(running, setOf(finishing.receive(), finishing.receive()))
                val settling = checkNotNull(runtime.snapshot(parent.owner.task.taskId))
                assertTrue(settling.execution.cancelRequested)
                assertFalse(settling.state.terminal)
                assertTrue(outbox().isEmpty())
                cleanupGate.complete(Unit)
                assertEquals(RuntimeState.CANCELLED, terminal().state)
                assertEquals(running, stopped.toSet())
                assertTrue(entered.tryReceive().isFailure)
                reopen()
                val results = engine(worker).results(query)
                assertEquals(3, results.size)
                assertTrue(results.all { it.status == SubagentStatus.CANCELLED })
                assertTrue(results.all { JsonFields.string(checkNotNull(it.envelope), "status") == "cancelled" })
                assertEquals(List(3) { "cancelled" }, taskStates().values.toList())
                assertEquals(List(3) { "pending" }, outbox().map { it.state })
            } finally {
                cleanupGate.complete(Unit)
            }
        }
    }

    @Test fun overBudgetAndDepthDenyBeforeAdmission(): Unit = runBlocking {
        val workerCalls = AtomicInteger()
        val worker = SubagentWorker { work ->
            assertEquals(3, work.depth)
            workerCalls.incrementAndGet()
            "answer A"
        }
        val first = s322Request("first", SubagentTask.ANSWER_A)
        withS322Fixture {
            start(depth = 3) { context, parent ->
                assertDenied("DEPTH") { engine(worker).run(context, parent, listOf(first)) }
            }
            assertEquals(RuntimeState.COMPLETED, terminal().state)
            assertTrue(taskStates().isEmpty())
        }
        withS322Fixture {
            val budget = ChatRunBudget("sess_s322_budget", maxRounds = 1, treeLimits = ChatTreeLimits(maxTokens = 10uL))
            start(depth = 2, budget = budget) { context, parent ->
                val engine = engine(worker)
                val owner = parent.owner
                val wrongGeneration = owner.copy(task = owner.task.copy(generation = owner.task.generation + 1))
                val second = s322Request("second", SubagentTask.ANSWER_A, 1uL)
                assertDenied("ROUNDS") { engine.run(context, parent, listOf(first.copy(quota = second.quota), second)) }
                assertDenied("TOKENS") { engine.run(context, parent, listOf(s322Request("over", SubagentTask.ANSWER_A, 11uL))) }
                assertDenied("PARENT") { engine.run(context, parent.copy(owner = wrongGeneration), listOf(first)) }
                assertDenied("PARENT") { engine.run(context, parent.copy(owner = owner.copy(sessionId = "sess_wrong")), listOf(first)) }
                assertDenied("PARENT") { engine.run(context, parent.copy(owner = owner.copy(workspaceId = "missing")), listOf(first)) }
                assertTrue(taskStates().isEmpty())
                assertTrue(outbox().isEmpty())
                assertEquals(0, workerCalls.get())
                val result = engine.run(context, parent, listOf(first)).single()
                assertEquals(SubagentStatus.COMPLETED, result.status)
                assertDenied("CONFLICT") { engine.run(context, parent.copy(budget = budget.copy(maxRounds = 2)), listOf(second)) }
                assertDenied("TOKENS") { engine.run(context, parent, listOf(second)) }
                assertEquals(listOf(result), engine.results(SubagentQuery(owner)))
            }
            assertEquals(RuntimeState.COMPLETED, terminal().state)
            assertEquals(1, workerCalls.get())
            assertEquals(listOf("completed"), taskStates().values.toList())
            assertEquals(1, outbox().size)
        }
    }

    private fun assertResults(success: SubagentResult, failure: SubagentResult, session: String) {
        assertNotEquals(success.run.runId, failure.run.runId)
        assertEquals(SubagentStatus.COMPLETED, success.status)
        assertEquals("answer A", success.message)
        assertEquals(SubagentStatus.FAILED, failure.status)
        assertEquals("worker_failed", failure.message)
        listOf(success, failure).forEach { result ->
            val envelope = checkNotNull(result.envelope)
            assertEquals("agent_completion", JsonFields.string(envelope, "type"))
            assertEquals(session, JsonFields.string(envelope, "parent_session_id"))
            assertEquals(result.run.taskId.value, JsonFields.string(envelope, "task_id"))
            assertEquals(result.run.runId, JsonFields.string(envelope, "run_id"))
            assertEquals("s322-parent-fixture", JsonFields.string(envelope, "correlation_id"))
        }
        assertEquals("answer A", JsonFields.string(checkNotNull(success.envelope), "final_output"))
        assertEquals("worker_failed", JsonFields.string(checkNotNull(failure.envelope), "error"))
    }

    private suspend fun assertDenied(reason: String, block: suspend () -> Any) {
        val rejection = runCatching { block() }.exceptionOrNull() as SubagentRejected
        assertEquals(reason, rejection.reason.name)
    }
}
