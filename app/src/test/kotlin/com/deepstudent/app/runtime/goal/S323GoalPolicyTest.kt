package com.deepstudent.app.runtime.goal

import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.features.chat.data.goal.SqlChatGoalStore
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class S323GoalPolicyTest {
    private val root = Files.createTempDirectory("s323-policy").toFile()

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun modelCannotPauseEvenWithAnActiveGoalAndNoPrivateDeclarationIsStored() = runBlocking {
        withS323GoalRuntime(root, listOf(s323Tool("goal_update", """{"status":"paused"}"""), s323Text("普通内容"))) { runtime, _ ->
            runtime.goals.create(S323_SESSION, "目标", 18L, s323Model())
            runtime.drain()
            assertEquals(ChatGoalStatus.BUDGET_LIMITED, runtime.goals.get(S323_SESSION)!!.status)
            assertEquals(2, runtime.network.requests)
            assertTrue(runtime.broker.pending().first().isEmpty())
            assertEquals(0L, runtime.chat.query("SELECT count(*) FROM chat_v2_blocks WHERE tool_name IS NOT NULL") { it.long(0) }.single())
        }
    }

    @Test fun forgedCrossSessionTargetCannotCompleteThisOrTheOtherGoal() = runBlocking {
        val forged = """{"status":"complete","session_id":"sess_other"}"""
        withS323GoalRuntime(root, listOf(s323Tool("goal_update", forged), s323Text("继续"))) { runtime, _ ->
            val now = Instant.parse("2026-12-03T00:00:00Z")
            SqlChatRepository(runtime.chat).save(
                ChatConversation(ChatSession("sess_other", "other", now.toString(), now.toString()), emptyList(), emptyList()),
            )
            val otherStore = SqlChatGoalStore { runtime.chat }
            val other = otherStore.create("sess_other", "别的会话目标", null, now)
            runtime.goals.create(S323_SESSION, "当前目标", 18L, s323Model())
            runtime.drain()
            assertEquals(ChatGoalStatus.BUDGET_LIMITED, runtime.goals.get(S323_SESSION)!!.status)
            assertEquals(other, otherStore.get("sess_other"))
            assertEquals(2, runtime.network.requests)
        }
    }

    @Test fun waitingUserResumesFromCommittedRealReplyAndStartsOneFurtherWake() = runBlocking {
        approved(
            listOf(
                s323Tool("goal_update", """{"status":"waiting_user"}"""),
                s323Text("请回答"),
                s323Text("收到回答，继续核查"),
                s323Tool("goal_update", """{"status":"complete"}"""),
                s323Text("核查完成"),
            ),
        ) { runtime, _ ->
            runtime.goals.create(S323_SESSION, "目标", null, s323Model())
            runtime.drain()
            assertEquals(ChatGoalStatus.WAITING_USER, runtime.goals.get(S323_SESSION)!!.status)
            assertEquals(2, runtime.network.requests)
            runtime.ports.generation.submit(request("real-answer", "真实用户回答"))
            runtime.drain()
            val goal = runtime.goals.get(S323_SESSION)!!
            assertEquals(ChatGoalStatus.COMPLETE, goal.status)
            assertEquals(2L, goal.accounting.continuationCount)
            assertEquals(43L, goal.accounting.tokensUsed)
            assertEquals(5, runtime.network.requests)
            assertEquals(2L, runtime.chat.query("SELECT count(*) FROM chat_v2_messages WHERE role='user'") { it.long(0) }.single())
        }
    }

    @Test fun completedGoalCannotResumeAndRealSendDoesNotRestartIt() = runBlocking {
        approved(
            listOf(s323Tool("goal_update", """{"status":"complete"}"""), s323Text("完成"), s323Text("普通用户轮")),
        ) { runtime, peers ->
            runtime.goals.create(S323_SESSION, "目标", null, s323Model())
            runtime.drain()
            val completed = runtime.goals.get(S323_SESSION)!!
            assertEquals(ChatGoalStatus.COMPLETE, completed.status)
            assertTrue(runCatching { runtime.goals.resume(S323_SESSION, completed.goalId, completed.revision, s323Model()) }.isFailure)
            runtime.ports.generation.submit(request("normal-after-complete", "普通新问题"))
            runtime.drain()
            assertEquals(completed, runtime.goals.get(S323_SESSION))
            assertEquals(3, runtime.network.requests)
            assertFalse(peers.last().captured().body.contains("goal_update"))
        }
    }

    @Test fun modelCannotInventAHigherBudgetThanTheExplicitUserAuthorization() = runBlocking {
        approved(
            listOf(s323Tool("goal_create", """{"objective":"目标","token_budget":8}"""), s323Text("未创建")),
        ) { runtime, _ ->
            runtime.goals.submit(request("budget-forgery", "只授权七个 token 的目标"), 7L)
            runtime.drain()
            assertNull(runtime.goals.get(S323_SESSION))
            assertEquals(2, runtime.network.requests)
        }
    }

    private fun request(id: String, text: String) =
        ChatGenerationRequest(id, S323_SESSION, null, ChatGenerationIntent.Send(text), listOf(s323Model()))

    private suspend fun approved(replies: List<ProviderReplayReply>, run: suspend (S323GoalFixture, List<ProviderReplayPeer>) -> Unit) =
        coroutineScope {
            withS323GoalRuntime(root, replies) { runtime, peers ->
                val approvals = launch {
                    runtime.broker.pending().collect { tickets -> tickets.forEach { runtime.broker.decide(it.address, true) } }
                }
                try {
                    run(runtime, peers)
                } finally {
                    approvals.cancelAndJoin()
                }
            }
        }
}
