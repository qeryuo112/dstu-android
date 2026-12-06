package com.deepstudent.app.runtime.goal

import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class S323GoalOwnershipTest {
    private val root = Files.createTempDirectory("s323-owner").toFile()

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun busyOrdinarySendCannotStealTheOwnedWakeCancellationHandle() = runBlocking {
        val held = ProviderReplayReply.sse(
            listOf("""{"choices":[{"delta":{"content":"owner-live"}}]}"""),
            keepOpen = true,
        )
        withS323GoalRuntime(root, listOf(held)) { runtime, peers ->
            runtime.goals.create(S323_SESSION, "目标", null, s323Model())
            peers.single().captured()
            withTimeout(10_000) {
                while (runtime.chat.query("SELECT count(*) FROM chat_v2_blocks WHERE content='owner-live'") { it.long(0) }.single() ==
                    0L
                ) {
                    delay(10)
                }
            }
            val competing = runCatching {
                runtime.ports.generation.submit(
                    ChatGenerationRequest("busy-user", S323_SESSION, null, ChatGenerationIntent.Send("另一个输入"), listOf(s323Model())),
                )
            }.getOrNull()
            if (competing != null) {
                val terminal = withTimeout(10_000) {
                    var snapshot = runtime.controller.snapshot(competing.taskId)!!
                    while (!snapshot.state.terminal) {
                        delay(10)
                        snapshot = runtime.controller.snapshot(competing.taskId)!!
                    }
                    snapshot
                }
                assertEquals(RuntimeState.FAILED, terminal.state)
            }
            val goal = runtime.goals.get(S323_SESSION)!!
            runtime.goals.pause(S323_SESSION, goal.goalId, goal.revision)
            runtime.drain()
            assertTrue(peers.single().disconnected())
            assertEquals(ChatGoalStatus.PAUSED, runtime.goals.get(S323_SESSION)!!.status)
            assertEquals(1, runtime.network.requests)
        }
    }
}
