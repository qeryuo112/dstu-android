package com.deepstudent.app.runtime.goal

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.deepstudent.app.runtime.tools.awaitS318Response
import com.deepstudent.app.runtime.tools.s318Request
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch

@RunWith(AndroidJUnit4::class)
class S323FormalGoalDeviceTest {
    @Test fun continuesUntilApprovedCompletionWithoutPersistingPrivateInputs() = runBlocking {
        withS323GoalDevice {
            val privateMarker = "s323-r2-private-goal"
            val objective = "$privateMarker <tablet> &"
            val answers = listOf("合成目标的初步发现", "合成目标的完成证据")
            val peer = peer(s323DeviceText(answers[0]), s323DeviceUpdate(ChatGoalStatus.COMPLETE), s323DeviceText(answers[1], 6, 7))
            val model = s323DeviceModel("http://127.0.0.1:${peer.port}/v1")
            val started = goals.create(sessionId, objective, null, model)
            val approval = updateTicket(started, count = 2, wake = true)
            assertEquals("no follow-up HTTP before approval", 2, peer.requestCount)
            approve(approval)
            val turns = assertTerminalTurns(settled(ChatGoalStatus.COMPLETE) { peer.requestCount }, List(2) { S323DeviceOutcome() })
            val goal = currentGoal()
            assertEquals(started.goalId, goal.goalId)
            assertEquals(ChatGoalStatus.COMPLETE, goal.status)
            assertEquals(2L, goal.accounting.continuationCount)
            assertEquals(31L, goal.accounting.tokensUsed)
            assertUsage(turns, 7, 24)
            assertEquals(3, peer.requestCount)
            val first = peer.s318Request(model) {}
            assertTrue("provider did not receive the private goal context", first.literal().contains(privateMarker))
            peer.s318Request(model) { assertTrue("goal tool was not offered", it?.literal()?.contains("goal_update") == true) }
            peer.s318Request(model) {}
            val hidden = listOf(privateMarker, s323DeviceCallId(ChatGoalStatus.COMPLETE))
            val conversation = history().conversation
            conversation.assertS323Content(listOf(S323_DEVICE_SEED), answers)
            conversation.assertS323PrivateGoalDataAbsent(hidden)
            assertReopened(goal, answers, hidden)
        }
    }

    @Test fun exactTokenExhaustionStopsBeforeSecondRequest() = runBlocking {
        withS323GoalDevice {
            val peer = peer(s323DeviceText("synthetic one-wake answer"))
            val model = s323DeviceModel("http://127.0.0.1:${peer.port}/v1")
            goals.create(sessionId, "synthetic exact budget", 7L, model)
            val goal = settled(ChatGoalStatus.BUDGET_LIMITED) { peer.requestCount }
            val turns = assertTerminalTurns(goal, listOf(S323DeviceOutcome()))
            assertEquals(1L, goal.accounting.continuationCount)
            assertEquals(7L, goal.accounting.tokensUsed)
            assertEquals(0L, goal.accounting.remainingTokens)
            assertUsage(turns, 7)
            assertEquals(1, peer.requestCount)
            peer.s318Request(model) {}
        }
    }

    @Test fun twentyContinuationsStopBeforeTwentyFirstRequest() = runBlocking {
        withS323GoalDevice {
            val peer = peer(*Array(20) { s323DeviceText("synthetic continuation ${it + 1}") })
            val model = s323DeviceModel("http://127.0.0.1:${peer.port}/v1")
            goals.create(sessionId, "synthetic continuation cap", null, model)
            val goal = settled(ChatGoalStatus.BUDGET_LIMITED) { peer.requestCount }
            val turns = assertTerminalTurns(goal, List(20) { S323DeviceOutcome() })
            assertNull(goal.accounting.tokenBudget)
            assertEquals(20L, goal.accounting.continuationCount)
            assertEquals(140L, goal.accounting.tokensUsed)
            assertUsage(turns, *LongArray(20) { 7L })
            assertEquals(20, peer.requestCount)
            repeat(20) { peer.s318Request(model) {} }
        }
    }

    @Test fun pauseDisconnectsAndExplicitResumeCompletesOnce() = runBlocking {
        withS323GoalDevice {
            val partial = "暂停前已落库的合成片段"
            val final = "显式继续后的合成完成证据"
            val held = heldPeer(s323DeviceHeld(partial))
            val firstModel = s323DeviceModel("${held.origin}/v1")
            val started = goals.create(sessionId, "synthetic resumable goal", null, firstModel)
            held.captured().assertS323DeviceRequest(firstModel, held.origin)
            val firstTurn = heldTurn(partial)
            val live = currentGoal()
            assertEquals(ChatGoalStatus.ACTIVE, live.status)
            assertEquals(started.goalId, live.goalId)
            assertEquals(ChatGoalStatus.PAUSED, goals.pause(sessionId, live.goalId, live.revision).status)
            assertTrue("paused client must send EOF", held.disconnected())
            val cancelled = assertTerminalTurns(live, listOf(S323DeviceOutcome(RuntimeState.CANCELLED)))
            assertEquals(firstTurn.owner, cancelled.single().owner)
            val paused = currentGoal()
            assertEquals(ChatGoalStatus.PAUSED, paused.status)
            assertEquals(1L, paused.accounting.continuationCount)
            history().conversation.assertS323Content(listOf(S323_DEVICE_SEED), listOf(partial))

            val peer = peer(s323DeviceUpdate(ChatGoalStatus.COMPLETE), s323DeviceText(final))
            val resumeModel = s323DeviceModel("http://127.0.0.1:${peer.port}/v1")
            val resumed = goals.resume(sessionId, paused.goalId, paused.revision, resumeModel)
            assertEquals(started.goalId, resumed.goalId)
            assertEquals(ChatGoalStatus.ACTIVE, resumed.status)
            val approval = updateTicket(resumed, count = 2, wake = true)
            assertEquals(1, peer.requestCount)
            approve(approval)
            val complete = settled(ChatGoalStatus.COMPLETE) { peer.requestCount }
            val turns = assertTerminalTurns(complete, listOf(S323DeviceOutcome(RuntimeState.CANCELLED), S323DeviceOutcome()))
            assertEquals(firstTurn.owner, turns.first().owner)
            assertEquals(approval.address.task, turns.last().owner)
            assertEquals(2L, currentGoal().accounting.continuationCount)
            assertEquals(2, peer.requestCount)
            repeat(2) { peer.s318Request(resumeModel) {} }
            history().conversation.assertS323Content(listOf(S323_DEVICE_SEED), listOf(partial, final))
        }
    }

    @Test fun ordinaryCancelStopsOwnedWakeAndKeepsPartialContent() = runBlocking {
        withS323GoalDevice {
            val partial = "普通取消前的合成片段"
            val held = heldPeer(s323DeviceHeld(partial))
            val model = s323DeviceModel("${held.origin}/v1")
            val started = goals.create(sessionId, "synthetic cancellable goal", null, model)
            held.captured().assertS323DeviceRequest(model, held.origin)
            val live = heldTurn(partial)
            assertEquals(started.goalId, live.goalId)
            assertEquals(ChatGoalStatus.ACTIVE, currentGoal().status)
            assertEquals(RuntimeCancelResult.Requested(live.owner.taskId), ports.generation.cancel(live.owner.taskId))
            assertTrue("cancelled client must send EOF", held.disconnected())
            val paused = settled(ChatGoalStatus.PAUSED)
            val turns = assertTerminalTurns(paused, listOf(S323DeviceOutcome(RuntimeState.CANCELLED)))
            assertEquals(live.owner, turns.single().owner)
            assertEquals(1L, paused.accounting.continuationCount)
            history().conversation.assertS323Content(listOf(S323_DEVICE_SEED), listOf(partial))
        }
    }

    @Test fun rateLimitAndTruncationStopWithoutRetry() = runBlocking {
        withS323GoalDevice {
            val peer = peer(MockResponse().setResponseCode(429).setHeader("Content-Type", "application/json").setBody("{}"))
            val model = s323DeviceModel("http://127.0.0.1:${peer.port}/v1")
            goals.create(sessionId, "synthetic limited goal", null, model)
            val limited = settled(ChatGoalStatus.USAGE_LIMITED) { peer.requestCount }
            assertTerminalTurns(limited, listOf(S323DeviceOutcome(RuntimeState.FAILED)))
            assertEquals(1L, limited.accounting.continuationCount)
            assertEquals(1, peer.requestCount)
            peer.s318Request(model) {}
            history().conversation.assertS323Content(listOf(S323_DEVICE_SEED), emptyList())
        }
        withS323GoalDevice {
            val partial = "截断前的合成片段"
            val peer = peer(s323DeviceTruncated(partial))
            val model = s323DeviceModel("http://127.0.0.1:${peer.port}/v1")
            goals.create(sessionId, "synthetic interrupted goal", null, model)
            val blocked = settled(ChatGoalStatus.BLOCKED) { peer.requestCount }
            assertTerminalTurns(blocked, listOf(S323DeviceOutcome(RuntimeState.INTERRUPTED)))
            assertEquals(1L, blocked.accounting.continuationCount)
            assertEquals(1, peer.requestCount)
            peer.s318Request(model) {}
            history().conversation.assertS323Content(listOf(S323_DEVICE_SEED), listOf(partial))
        }
    }

    @Test fun waitingUserOnlyResumesAfterRealConversationSend() = runBlocking {
        withS323GoalDevice {
            val question = "合成问句：哪一项是你的选择？"
            val realReply = "合成用户答复：第一项。"
            val final = "已采纳合成答复并完成。"
            val questionGate = CountDownLatch(1)
            val peer = scriptedPeer(
                listOf(
                    { s323DeviceUpdate(ChatGoalStatus.WAITING_USER) },
                    { questionGate.awaitS318Response(s323DeviceTextFrames(question, 3, 4)) },
                    { s323DeviceUpdate(ChatGoalStatus.COMPLETE) },
                    { s323DeviceText(final, 6, 7) },
                ),
            )
            val model = s323DeviceModel("http://127.0.0.1:${peer.port}/v1")
            try {
                val started = goals.create(sessionId, "synthetic goal needing user input", null, model)
                val waitTicket = updateTicket(started, count = 1, wake = true)
                assertEquals(1, peer.requestCount)
                approve(waitTicket)
                repeat(2) { peer.s318Request(model) {} }
                // Hold the question until this observer sees WAITING_USER; the next emission sees the owner's terminal refresh.
                val waiting = withTimeout(S323_DEVICE_TIMEOUT) {
                    goals.observe(sessionId).filterNotNull().onEach {
                        assertEquals(ChatGoalStatus.WAITING_USER, it.status)
                        questionGate.countDown()
                    }.drop(1).first()
                }
                val first = assertTerminalTurns(waiting, listOf(S323DeviceOutcome()))
                assertEquals(1L, waiting.accounting.continuationCount)
                assertEquals(18L, waiting.accounting.tokensUsed)
                assertUsage(first, 18)
                assertEquals("only the approved question round before Send", 2, peer.requestCount)
                val before = history()
                before.conversation.assertS323Content(listOf(S323_DEVICE_SEED), listOf(question))

                val sent = ports.generation.submit(
                    ChatGenerationRequest(
                        "s323-device-real-send",
                        sessionId,
                        before.revision,
                        ChatGenerationIntent.Send(realReply),
                        listOf(model),
                    ),
                )
                assertFalse(sent.deduplicated)
                val finishTicket = updateTicket(started, count = 2, wake = false)
                assertEquals(sent.taskId, finishTicket.address.task.taskId)
                assertFalse(finishTicket.address == waitTicket.address)
                assertEquals(3, peer.requestCount)
                approve(finishTicket)
                val complete = settled(ChatGoalStatus.COMPLETE) { peer.requestCount }
                val turns = assertTerminalTurns(complete, listOf(S323DeviceOutcome(), S323DeviceOutcome(wake = false)))
                val goal = currentGoal()
                assertEquals(started.goalId, goal.goalId)
                assertEquals(ChatGoalStatus.COMPLETE, goal.status)
                assertEquals(1L, goal.accounting.continuationCount)
                assertEquals(42L, goal.accounting.tokensUsed)
                assertUsage(turns, 18, 24)
                assertEquals(4, peer.requestCount)
                repeat(2) { peer.s318Request(model) {} }
                history().conversation.assertS323Content(listOf(S323_DEVICE_SEED, realReply), listOf(question, final))
            } finally {
                questionGate.countDown()
            }
        }
    }

    @Test fun sameExplicitlyConfirmedCustomModelRemainsUsableOnFollowingWake() = runBlocking {
        withS323GoalDevice {
            val answers = listOf("合成未知模型首轮正文", "合成未知模型续轮正文")
            val peer = peer(s323DeviceText(answers[0]), s323DeviceText(answers[1]))
            val model = s323DeviceModel("http://127.0.0.1:${peer.port}/v1", custom = true)
            goals.create(sessionId, "synthetic verified custom model goal", 14L, model)
            val goal = settled(ChatGoalStatus.BUDGET_LIMITED) { peer.requestCount }
            val turns = assertTerminalTurns(goal, List(2) { S323DeviceOutcome() })
            assertEquals(2, peer.requestCount)
            assertEquals(2L, goal.accounting.continuationCount)
            assertEquals(14L, goal.accounting.tokensUsed)
            assertEquals(0L, goal.accounting.remainingTokens)
            assertUsage(turns, 7, 7)
            repeat(2) { peer.s318Request(model) {} }
            history().conversation.assertS323Content(listOf(S323_DEVICE_SEED), answers)
        }
    }
}
