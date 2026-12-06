package com.deepstudent.app.runtime.goal

import com.deepstudent.app.runtime.MainGenerationAttachments
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.data.goal.SqlChatGoalStore
import com.deepstudent.services.runtime.api.BusinessCompletion
import com.deepstudent.services.runtime.api.BusinessCompletionSource
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

class S323GoalReviewFollowupTest {
    private val root = Files.createTempDirectory("s323-review").toFile()

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun explicitResumeDuringCancelledTerminalStartsExactlyOneNewRealWake() = runBlocking {
        withPausedWake(
            listOf(held(), s323Tool("goal_update", """{"status":"complete"}"""), s323Text("完成")),
        ) { runtime, peers, latch ->
            val paused = runtime.goals.get(S323_SESSION)!!
            runtime.goals.resume(S323_SESSION, paused.goalId, paused.revision, s323Model())
            assertEquals(1, runtime.network.requests)
            latch.release.complete(Unit)
            peers[1].captured()
            runtime.drain()
            val complete = runtime.goals.get(S323_SESSION)!!
            assertEquals(ChatGoalStatus.COMPLETE, complete.status)
            assertEquals(2L, complete.accounting.continuationCount)
            assertEquals(3, runtime.network.requests)
            assertEquals(RuntimeState.CANCELLED, runtime.controller.snapshot(latch.entered.await())!!.state)
        }
    }

    @Test fun pauseRevokesTheExplicitResumeQueuedBehindCancelledTerminal() = runBlocking {
        withPausedWake(listOf(held())) { runtime, _, latch ->
            val paused = runtime.goals.get(S323_SESSION)!!
            val resumed = runtime.goals.resume(S323_SESSION, paused.goalId, paused.revision, s323Model())
            runtime.goals.pause(S323_SESSION, resumed.goalId, resumed.revision)
            latch.release.complete(Unit)
            runtime.drain()
            val final = runtime.goals.get(S323_SESSION)!!
            assertEquals(ChatGoalStatus.PAUSED, final.status)
            assertEquals(1L, final.accounting.continuationCount)
            assertEquals(1, runtime.network.requests)
        }
    }

    @Test fun clearRevokesTheExplicitResumeQueuedBehindCancelledTerminal() = runBlocking {
        withPausedWake(listOf(held())) { runtime, _, latch ->
            val paused = runtime.goals.get(S323_SESSION)!!
            val resumed = runtime.goals.resume(S323_SESSION, paused.goalId, paused.revision, s323Model())
            runtime.goals.clear(S323_SESSION, resumed.goalId, resumed.revision)
            latch.release.complete(Unit)
            runtime.drain()
            assertNull(runtime.goals.get(S323_SESSION))
            assertEquals(1, runtime.network.requests)
        }
    }

    @Test fun busyOrdinaryStreamRejectsCreateBeforePersistingAnyGoalAndIsNotCancelled() = runBlocking {
        withS323GoalRuntime(root, listOf(held())) { runtime, peers ->
            val task = runtime.ports.generation.submit(userRequest("ordinary-before-create"))
            peers.single().captured()
            readback(runtime)
            try {
                val creation = runCatching { runtime.goals.create(S323_SESSION, "目标", null, s323Model()) }
                assertTrue("busy create must be rejected", creation.isFailure)
                assertNull(runtime.goals.get(S323_SESSION))
                assertFalse(runtime.controller.snapshot(task.taskId)!!.execution.cancelRequested)
                assertEquals(1, runtime.network.requests)
            } finally {
                runtime.ports.generation.cancel(task.taskId)
                runtime.drain()
            }
        }
    }

    @Test fun unidentifiedBusyOrdinaryStreamLeavesResumePaused() = runBlocking {
        withS323GoalRuntime(root, listOf(held())) { runtime, peers ->
            val store = SqlChatGoalStore { runtime.chat }
            val at = Instant.parse("2026-12-03T00:00:00Z")
            val goal = store.create(S323_SESSION, "目标", null, at)
            val paused = store.pause(S323_SESSION, goal.goalId, goal.revision, at)
            val task = runtime.ports.generation.submit(userRequest("ordinary-before-resume"))
            peers.single().captured()
            readback(runtime)
            try {
                runCatching { runtime.goals.resume(S323_SESSION, paused.goalId, paused.revision, s323Model()) }
                val final = runtime.goals.get(S323_SESSION)!!
                assertEquals(ChatGoalStatus.PAUSED, final.status)
                assertEquals(paused.revision, final.revision)
                assertEquals(0L, final.accounting.continuationCount)
                assertFalse(runtime.controller.snapshot(task.taskId)!!.execution.cancelRequested)
                assertEquals(1, runtime.network.requests)
            } finally {
                runtime.ports.generation.cancel(task.taskId)
                runtime.drain()
            }
        }
    }

    @Test fun editDoesNotCancelSuccessfulOldTurnAndContinuesWithLatestSameGoalSettings() = runBlocking {
        withLatchedTerminal(
            RuntimeState.COMPLETED,
            listOf(s323Text("首轮尚未完成"), s323Tool("goal_update", """{"status":"complete"}"""), s323Text("完成")),
        ) { runtime, peers, latch ->
            runtime.goals.create(S323_SESSION, "原目标", null, s323Model())
            val oldTask = withTimeout(10_000) { latch.entered.await() }
            val goal = runtime.goals.get(S323_SESSION)!!
            runtime.goals.edit(S323_SESSION, goal.goalId, goal.revision, "改写后的目标", 100000L)
            assertFalse(runtime.controller.snapshot(oldTask)!!.execution.cancelRequested)
            assertEquals(1, runtime.network.requests)
            latch.release.complete(Unit)
            assertTrue(peers[1].captured().body.contains("改写后的目标"))
            runtime.drain()
            val final = runtime.goals.get(S323_SESSION)!!
            assertEquals(goal.goalId, final.goalId)
            assertEquals(ChatGoalStatus.COMPLETE, final.status)
            assertEquals(2L, final.accounting.continuationCount)
            assertEquals(3, runtime.network.requests)
            assertEquals(RuntimeState.COMPLETED, runtime.controller.snapshot(oldTask)!!.state)
        }
    }

    @Test fun actualModelConfigMismatchBlocksUnclaimedWakeWithZeroProviderRequests() = runBlocking {
        withS323GoalRuntime(root, emptyList()) { runtime, _ ->
            val selected = s323Model()
            val rejected = ChatGenerationModel(selected.modelId, "cfg_not_the_selected_route", selected.route)
            runtime.goals.create(S323_SESSION, "目标", null, rejected)
            runtime.drain()
            val goal = runtime.goals.get(S323_SESSION)!!
            assertEquals(ChatGoalStatus.BLOCKED, goal.status)
            assertEquals(0L, goal.accounting.continuationCount)
            assertEquals(0, runtime.network.requests)
            assertEquals(0L, runtime.chat.query("SELECT count(*) FROM __android_chat_goal_turns") { it.long(0) }.single())
        }
    }

    @Test fun explicitUserCancelBeforeBeginPausesOnlyTheCapturedWake() = runBlocking {
        val entered = CompletableDeferred<TaskId>()
        withS323GoalRuntime(
            root,
            emptyList(),
            attachments = MainGenerationAttachments { plan, _ ->
                entered.complete(plan.attempt.taskId)
                awaitCancellation()
            },
        ) { runtime, _ ->
            runtime.goals.create(S323_SESSION, "目标", null, s323Model())
            val task = withTimeout(10_000) { entered.await() }
            runtime.ports.generation.cancel(task)
            runtime.drain()
            val goal = runtime.goals.get(S323_SESSION)!!
            assertEquals(ChatGoalStatus.PAUSED, goal.status)
            assertEquals(0L, goal.accounting.continuationCount)
            assertEquals(0, runtime.network.requests)
            assertEquals(RuntimeState.CANCELLED, runtime.controller.snapshot(task)!!.state)
        }
    }

    private suspend fun withPausedWake(
        replies: List<ProviderReplayReply>,
        run: suspend (S323GoalFixture, List<ProviderReplayPeer>, CompletionLatch) -> Unit,
    ) = withLatchedTerminal(RuntimeState.CANCELLED, replies) { runtime, peers, latch ->
        runtime.goals.create(S323_SESSION, "目标", null, s323Model())
        peers.first().captured()
        readback(runtime)
        val active = runtime.goals.get(S323_SESSION)!!
        runtime.goals.pause(S323_SESSION, active.goalId, active.revision)
        val task = withTimeout(10_000) { latch.entered.await() }
        assertFalse(runtime.controller.snapshot(task)!!.state.terminal)
        run(runtime, peers, latch)
    }

    private suspend fun withLatchedTerminal(
        state: RuntimeState,
        replies: List<ProviderReplayReply>,
        run: suspend (S323GoalFixture, List<ProviderReplayPeer>, CompletionLatch) -> Unit,
    ) = coroutineScope {
        val latch = CompletionLatch(state)
        withS323GoalRuntime(root, replies, completionWrapper = latch::wrap) { runtime, peers ->
            val approvals =
                launch { runtime.broker.pending().collect { tickets -> tickets.forEach { runtime.broker.decide(it.address, true) } } }
            try {
                run(runtime, peers, latch)
            } finally {
                latch.release.complete(Unit)
                approvals.cancelAndJoin()
            }
        }
    }

    private fun held() = ProviderReplayReply.sse(
        listOf("""{"choices":[{"delta":{"content":"review-live"}}]}"""),
        keepOpen = true,
    )

    private fun userRequest(id: String) =
        ChatGenerationRequest(id, S323_SESSION, null, ChatGenerationIntent.Send("普通输入"), listOf(s323Model()))

    private suspend fun readback(runtime: S323GoalFixture) = withTimeout(10_000) {
        while (runtime.chat.query("SELECT count(*) FROM chat_v2_blocks WHERE content='review-live'") { it.long(0) }.single() ==
            0L
        ) {
            delay(10)
        }
    }
}

private class CompletionLatch(private val state: RuntimeState) {
    val entered = CompletableDeferred<TaskId>()
    val release = CompletableDeferred<Unit>()
    private val held = AtomicBoolean()

    fun wrap(source: BusinessCompletionSource): BusinessCompletionSource = object : BusinessCompletionSource by source {
        override suspend fun find(taskId: TaskId, generation: Long): BusinessCompletion? {
            val fact = source.find(taskId, generation)
            if (fact?.state == state && held.compareAndSet(false, true)) {
                entered.complete(taskId)
                release.await()
            }
            return fact
        }
    }
}
