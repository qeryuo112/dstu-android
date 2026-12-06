package com.deepstudent.app.runtime.goal

import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class S323GoalStopsTest {
    private val root = Files.createTempDirectory("s323-stops").toFile()

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun exactFirstRoundBudgetStopsBeforeAnotherProviderRequest() = runBlocking {
        withS323GoalRuntime(root, listOf(s323Text("尚未完成"))) { runtime, _ ->
            runtime.goals.create(S323_SESSION, "目标", 7L, s323Model())
            runtime.drain()
            val goal = runtime.goals.get(S323_SESSION)!!
            assertEquals(ChatGoalStatus.BUDGET_LIMITED, goal.status)
            assertEquals(7L, goal.accounting.tokensUsed)
            assertEquals(1L, goal.accounting.continuationCount)
            assertEquals(1, runtime.network.requests)
        }
    }

    @Test fun provider429PersistsUsageLimitedAndNeverLoops() = runBlocking {
        withS323GoalRuntime(root, listOf(ProviderReplayReply.rejection(429))) { runtime, _ ->
            runtime.goals.create(S323_SESSION, "目标", null, s323Model())
            runtime.drain()
            val goal = runtime.goals.get(S323_SESSION)!!
            assertEquals(ChatGoalStatus.USAGE_LIMITED, goal.status)
            assertEquals(1L, goal.accounting.continuationCount)
            assertEquals(1, runtime.network.requests)
        }
    }

    @Test fun truncatedStreamPersistsPartialContentAndBlockedWithoutAnotherRequest() = runBlocking {
        withS323GoalRuntime(
            root,
            listOf(ProviderReplayReply.sse(listOf("""{"choices":[{"delta":{"content":"真实半截"}}]}"""))),
        ) { runtime, _ ->
            runtime.goals.create(S323_SESSION, "目标", null, s323Model())
            runtime.drain()
            assertEquals(ChatGoalStatus.BLOCKED, runtime.goals.get(S323_SESSION)!!.status)
            assertEquals(1, runtime.network.requests)
            assertEquals(1L, runtime.chat.query("SELECT count(*) FROM chat_v2_blocks WHERE content='真实半截'") { it.long(0) }.single())
        }
    }

    @Test fun pauseClosesOnlyOwnedWakeAndExplicitResumeRunsNextApprovedRound() = runBlocking {
        withS323GoalRuntime(
            root,
            listOf(held("续轮流内容"), s323Tool("goal_update", """{"status":"complete"}"""), s323Text("完成")),
        ) { runtime, peers ->
            val approvals =
                launch { runtime.broker.pending().collect { it.forEach { ticket -> runtime.broker.decide(ticket.address, true) } } }
            try {
                runtime.goals.create(S323_SESSION, "目标", null, s323Model())
                peers.first().captured()
                readback(runtime, "续轮流内容")
                val live = runtime.goals.get(S323_SESSION)!!
                runtime.goals.pause(S323_SESSION, live.goalId, live.revision)
                runtime.drain()
                assertTrue(peers.first().disconnected())
                val paused = runtime.goals.get(S323_SESSION)!!
                assertEquals(ChatGoalStatus.PAUSED, paused.status)
                assertEquals(1, runtime.network.requests)
                runtime.goals.resume(S323_SESSION, paused.goalId, paused.revision, s323Model())
                runtime.drain()
                val complete = runtime.goals.get(S323_SESSION)!!
                assertEquals(ChatGoalStatus.COMPLETE, complete.status)
                assertEquals(2L, complete.accounting.continuationCount)
                assertEquals(3, runtime.network.requests)
            } finally {
                approvals.cancelAndJoin()
            }
        }
    }

    @Test fun userCancelOfOwnedWakePausesAndStopsAfterRealSocketClose() = runBlocking {
        withS323GoalRuntime(root, listOf(held("取消前内容"))) { runtime, peers ->
            runtime.goals.create(S323_SESSION, "目标", null, s323Model())
            peers.first().captured()
            readback(runtime, "取消前内容")
            val task = runtime.chat.query("SELECT task_id FROM __android_chat_generation WHERE state='running'") {
                TaskId.parse(it.text(0))
            }.single()
            runtime.ports.generation.cancel(task)
            runtime.drain()
            assertTrue(peers.first().disconnected())
            assertEquals(ChatGoalStatus.PAUSED, runtime.goals.get(S323_SESSION)!!.status)
            assertEquals(1, runtime.network.requests)
        }
    }

    @Test fun waitingUserIsIdleUntilRealSendAndPauseDoesNotCancelThatOrdinaryStream() = runBlocking {
        withS323GoalRuntime(
            root,
            listOf(s323Tool("goal_update", """{"status":"waiting_user"}"""), s323Text("请回答"), held("用户轮流内容")),
        ) { runtime, peers ->
            val approvals =
                launch { runtime.broker.pending().collect { it.forEach { ticket -> runtime.broker.decide(ticket.address, true) } } }
            try {
                runtime.goals.create(S323_SESSION, "目标", null, s323Model())
                runtime.drain()
                assertEquals(ChatGoalStatus.WAITING_USER, runtime.goals.get(S323_SESSION)!!.status)
                assertEquals(2, runtime.network.requests)
                val task = runtime.ports.generation.submit(
                    ChatGenerationRequest("answer", S323_SESSION, null, ChatGenerationIntent.Send("真实回答"), listOf(s323Model())),
                )
                peers.last().captured()
                readback(runtime, "用户轮流内容")
                val active = runtime.goals.get(S323_SESSION)!!
                assertEquals(ChatGoalStatus.ACTIVE, active.status)
                runtime.goals.pause(S323_SESSION, active.goalId, active.revision)
                assertFalse(runtime.controller.snapshot(task.taskId)!!.state.terminal)
                assertFalse(runtime.controller.snapshot(task.taskId)!!.execution.cancelRequested)
                runtime.ports.generation.cancel(task.taskId)
                runtime.drain()
                assertTrue(peers.last().disconnected())
                assertEquals(ChatGoalStatus.PAUSED, runtime.goals.get(S323_SESSION)!!.status)
                assertEquals(1L, runtime.goals.get(S323_SESSION)!!.accounting.continuationCount)
                assertEquals(3, runtime.network.requests)
                assertEquals(2L, runtime.chat.query("SELECT count(*) FROM chat_v2_messages WHERE role='user'") { it.long(0) }.single())
            } finally {
                approvals.cancelAndJoin()
            }
        }
    }

    @Test fun explicitlyAuthorizedModelCreateContinuesAfterCommittedUserTurn() = runBlocking {
        withS323GoalRuntime(
            root,
            listOf(
                s323Tool("goal_create", """{"objective":"明确目标"}"""),
                s323Text("首轮推进"),
                s323Tool("goal_update", """{"status":"complete"}"""),
                s323Text("证据完成"),
            ),
        ) { runtime, peers ->
            val approvals =
                launch { runtime.broker.pending().collect { it.forEach { ticket -> runtime.broker.decide(ticket.address, true) } } }
            try {
                runtime.goals.submit(
                    ChatGenerationRequest(
                        "create-authorized",
                        S323_SESSION,
                        null,
                        ChatGenerationIntent.Send("明确提出目标"),
                        listOf(s323Model()),
                    ),
                    null,
                )
                runtime.drain()
                val goal = runtime.goals.get(S323_SESSION)!!
                assertEquals(ChatGoalStatus.COMPLETE, goal.status)
                assertEquals(1L, goal.accounting.continuationCount)
                assertEquals(36L, goal.accounting.tokensUsed)
                assertEquals(4, runtime.network.requests)
                assertTrue(peers.first().captured().body.contains("goal_create"))
                assertEquals(
                    0L,
                    runtime.chat.query("SELECT count(*) FROM chat_v2_blocks WHERE tool_name IS NOT NULL") {
                        it.long(0)
                    }.single(),
                )
            } finally {
                approvals.cancelAndJoin()
            }
        }
    }

    private fun held(content: String) = ProviderReplayReply.sse(
        listOf("""{"choices":[{"delta":{"content":"$content"}}]}"""),
        keepOpen = true,
    )

    private suspend fun readback(runtime: S323GoalFixture, text: String) = withTimeout(10_000) {
        while (runtime.chat.query("SELECT content FROM chat_v2_blocks") {
                if (it.isNull(0)) null else it.text(0)
            }.none { it == text }
        ) {
            delay(10)
        }
    }
}
