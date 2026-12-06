package com.deepstudent.app.runtime.goal

import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import kotlinx.coroutines.cancelAndJoin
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

class S323GoalRuntimeTest {
    private val root = Files.createTempDirectory("s323-app").toFile()

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun explicitGoalRunsTwoWakesAndCompletesOnlyAfterRealBrokerApprovalWithoutPersistingPrivateTools() = runBlocking {
        val replies = listOf(
            s323Text("已核查，尚未完成"),
            s323Tool("goal_update", """{"status":"complete"}"""),
            s323Text("已完成证据核查", 6, 7),
        )
        withS323GoalRuntime(root, replies) { runtime, peers ->
            val approvals = launch {
                runtime.broker.pending().collect { tickets ->
                    tickets.forEach { assertTrue(runtime.broker.decide(it.address, allow = true)) }
                }
            }
            try {
                runtime.goals.create(S323_SESSION, "<资料> &", null, s323Model())
                withTimeout(10_000) { runtime.drain() }
                val goal = runtime.goals.get(S323_SESSION)!!
                assertEquals(ChatGoalStatus.COMPLETE, goal.status)
                assertEquals(2L, goal.accounting.continuationCount)
                assertEquals(31L, goal.accounting.tokensUsed)
                assertEquals(3, runtime.network.requests)
                assertEquals(1L, runtime.chat.query("SELECT count(*) FROM chat_v2_messages WHERE role='user'") { it.long(0) }.single())
                val blocks = runtime.chat.query("SELECT block_type,content,tool_name FROM chat_v2_blocks") {
                    listOf(it.text(0), if (it.isNull(1)) "" else it.text(1), if (it.isNull(2)) "" else it.text(2))
                }.flatten()
                assertTrue(blocks.contains("已核查，尚未完成"))
                assertTrue(blocks.contains("已完成证据核查"))
                assertFalse(blocks.any { it.contains("goal_update") || it.contains("<资料>") })
                val first = peers.first().captured().body
                assertTrue(first.contains("&lt;资料&gt; &amp;"))
                assertFalse(first.contains("&amp;lt;"))
                assertTrue(first.contains("goal_update"))
            } finally {
                approvals.cancelAndJoin()
            }
        }
    }

    @Test fun ordinaryUnapprovedSendDoesNotAdvertiseCreateAndForgedDeclarationCannotMutateOrPersistGoal() = runBlocking {
        withS323GoalRuntime(
            root,
            listOf(s323Tool("goal_create", """{"objective":"private-forgery"}"""), s323Text("普通回复")),
        ) { runtime, peers ->
            runtime.ports.generation.submit(
                ChatGenerationRequest("unapproved", S323_SESSION, null, ChatGenerationIntent.Send("普通问题"), listOf(s323Model())),
            )
            runtime.drain()
            assertFalse(peers.first().captured().body.contains("goal_create"))
            assertNull(runtime.goals.get(S323_SESSION))
            assertEquals(2, runtime.network.requests)
            assertEquals(
                0L,
                runtime.chat.query("SELECT count(*) FROM chat_v2_blocks WHERE tool_name IS NOT NULL OR content LIKE '%private-forgery%'") {
                    it.long(0)
                }.single(),
            )
        }
    }
}
