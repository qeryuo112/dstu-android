package com.deepstudent.app.runtime.subagent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.subagent.S322FormalSubagentFrames.A
import com.deepstudent.app.runtime.subagent.S322FormalSubagentFrames.B
import com.deepstudent.app.runtime.subagent.S322FormalSubagentFrames.OUTPUT
import com.deepstudent.app.runtime.subagent.S322FormalSubagentFrames.TASK_A
import com.deepstudent.app.runtime.subagent.S322FormalSubagentFrames.TASK_B
import com.deepstudent.app.runtime.subagent.S322FormalSubagentFrames.TOOL
import com.deepstudent.app.runtime.tools.S318FormalChatToolLoopFixture
import com.deepstudent.app.runtime.tools.S318FormalUsage
import com.deepstudent.app.runtime.tools.s318Request
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentStatus
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class S322FormalSubagentDeviceTest {
    private lateinit var fixture: S322FormalSubagentFixture

    @Before fun isolatedApp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        fixture = S322FormalSubagentFixture(DstuApplication.from(context))
    }

    @Test fun realChildCompletesAndFailsWithIdempotentDelivery(): Unit = runBlocking {
        fixture.withSelected { enablement ->
            val peer = peer(
                { s318Sse(S322FormalSubagentFrames.calls(A to task(TASK_A), B to task(TASK_B))) },
                { s318Sse(S322FormalSubagentFrames.stop(OUTPUT, 4, 2)) },
                { MockResponse().setResponseCode(503) },
                ::parentStop,
            )
            val model = model(peer, maxRounds = 4)
            submit(model)
            assertAdvertised(peer.s318Request(model) {})
            val first = approveChild(peer, 1)
            assertChildResponse(peer, model, TASK_A)
            val second = ticket(first.address)
            assertEquals(first.address.task, second.address.task)
            assertEquals(first.binding.resource, second.binding.resource)
            assertEquals("tool $TOOL for APP", second.reviewText)
            assertEquals(2, peer.requestCount)
            assertTrue(approve(second))
            assertChildResponse(peer, model, TASK_B)
            val continuation = peer.s318Request(model) {}
            assertAdvertised(continuation)
            val envelopes = checkContinuation(continuation)
            val owner = await(RuntimeState.COMPLETED)
            assertEquals(first.address.task, owner)
            assertApprovalRows(owner, first to RuntimeApprovalState.APPROVED, second to RuntimeApprovalState.APPROVED)
            assertEquals(listOf(A, B), committedToolIds())
            assertEquals(listOf(S318FormalUsage(9, 4, 13, "api", "success")), receipts())
            assertEquals(4L, budget(model)?.rounds)
            assertEquals(2uL, budget(model)?.toolCalls)
            assertEquals(4, peer.requestCount)
            enablement.close()
            assertDelivery(owner, envelopes)
            fixture.assertNoLiveParent(owner)
        }
    }

    @Test fun parentCancelWhileChildProviderIsOpenSettlesWithoutSuccess(): Unit = runBlocking {
        fixture.withSelected {
            S322FormalSubagentOpenPeer(S322FormalSubagentFrames.calls(A to task(TASK_A))).use { peer ->
                val model = s322HoldModel(peer)
                submit(model)
                assertAdvertised(peer.parentRequest())
                val approved = ticket()
                assertEquals("tool $TOOL for APP", approved.reviewText)
                assertEquals(1, peer.requestCount)
                assertTrue(fixture.rows(approved.address.task).isEmpty())
                assertTrue(approve(approved))
                assertS322Child(peer.childRequest(), TASK_A)
                assertEquals("running", fixture.rows(approved.address.task).single().state)
                cancel()
                val owner = await(RuntimeState.CANCELLED)
                assertTrue("parent did not disconnect the held child connection", peer.disconnected())
                assertEquals(2, peer.requestCount)
                val cancelled = fixture.rows(owner).single()
                assertEquals("cancelled", cancelled.state)
                assertEquals(JsonValue.text("cancelled"), cancelled.payload?.get("status"))
                assertEquals(JsonValue.text("parent_cancelled"), cancelled.payload?.get("error"))
                assertNull(cancelled.payload?.get("final_output"))
                assertEquals("pending", cancelled.deliveryState)
                assertEquals(0L, cancelled.attempts)
                assertTrue(fixture.host().inbox(sessionId, owner).isEmpty())
                assertTrue(committedToolIds().isEmpty())
                assertEquals(listOf("cancelled"), factStates(owner))
                assertEquals(listOf(S318FormalUsage(2, 1, 3, "api", "cancelled")), receipts())
                assertApprovalRows(owner, approved to RuntimeApprovalState.APPROVED)
                fixture.assertNoLiveParent(owner)
            }
        }
    }

    @Test fun remainingBudgetAndDepthRejectBeforeWorkerRequest(): Unit = runBlocking {
        assertExhaustedRounds()
        assertRejectedCall(SubagentLimits.MAX_DEPTH, task(TASK_A), "SUBAGENT_DEPTH", true)
        val forged = JsonValue.Object.Builder().put("task", TASK_A).put("workspace_id", "unselected").put("model", "unapproved").build()
        assertRejectedCall(null, forged, "ARGUMENTS_INVALID", false)
        assertOrdinaryChatStillWorks()
    }

    private suspend fun assertExhaustedRounds() = fixture.withSelected {
        val peer = peer({ s318Sse(S322FormalSubagentFrames.calls(A to task(TASK_A))) })
        val model = model(peer, maxRounds = 1)
        submit(model)
        assertAdvertised(peer.s318Request(model) {})
        val approved = approveChild(peer, 1)
        val owner = await(RuntimeState.FAILED)
        assertEquals(1, peer.requestCount)
        assertEquals("CHAT_BUDGET_ROUNDS", history().blocks.single { it.type == "mcp_tool" }.details.error)
        assertEquals(1L, budget(model)?.rounds)
        assertNoAdmission(owner)
        assertApprovalRows(owner, approved to RuntimeApprovalState.APPROVED)
    }

    private suspend fun assertRejectedCall(depth: Int?, args: JsonValue.Object, code: String, approve: Boolean) =
        fixture.withSelected(depth) {
            val peer = peer({ s318Sse(S322FormalSubagentFrames.calls(A to args)) }, ::parentStop)
            val model = model(peer, maxRounds = 2)
            submit(model)
            assertAdvertised(peer.s318Request(model) {})
            val approved = if (approve) approveChild(peer, 1) else null
            val tool = peer.s318Request(model) {}.s322Messages().single { it["role"] == JsonValue.text("tool") }
            assertEquals(JsonValue.obj("error" to JsonValue.text(code)), JsonValue.parseObject((tool["content"] as JsonValue.Text).value))
            val owner = await(RuntimeState.COMPLETED)
            assertEquals(2L, budget(model)?.rounds)
            assertEquals(2, peer.requestCount)
            assertEquals(code, history().blocks.single { it.type == "mcp_tool" }.details.error)
            assertNoAdmission(owner)
            if (approved == null) assertApprovalRows(owner) else assertApprovalRows(owner, approved to RuntimeApprovalState.APPROVED)
        }

    private suspend fun assertOrdinaryChatStillWorks() = fixture.withSelected { enablement ->
        enablement.close()
        val peer = peer(::parentStop)
        val model = model(peer, maxRounds = 1)
        submit(model)
        val body = peer.s318Request(model) {}
        assertFalse(JsonValue.text(TOOL) in body.s322ToolNames())
        assertTrue(JsonValue.text("builtin-workspace_propose_edit") in body.s322ToolNames())
        val owner = await(RuntimeState.COMPLETED)
        assertEquals(1, peer.requestCount)
        assertNoAdmission(owner)
        assertApprovalRows(owner)
    }

    private suspend fun S318FormalChatToolLoopFixture.assertDelivery(owner: RuntimeTaskGeneration, envelopes: List<JsonValue.Object>) {
        val host = fixture.host()
        val firstRead = host.inbox(sessionId, owner)
        assertEquals(envelopes.toSet(), firstRead.map { it.envelope }.toSet())
        assertEquals(setOf(SubagentStatus.COMPLETED, SubagentStatus.FAILED), firstRead.map { it.status }.toSet())
        val stale = owner.copy(generation = owner.generation + 1)
        assertTrue(host.inbox(sessionId, stale).isEmpty())
        for (result in firstRead) {
            assertEquals(SubagentDelivery.REJECTED, host.deliver(sessionId, stale, result.run.runId))
            assertEquals(SubagentDelivery.ALREADY_DELIVERED, host.deliver(sessionId, owner, result.run.runId))
        }
        assertEquals(firstRead, fixture.reopenInbox(sessionId, owner))
        assertEquals(listOf(1L, 1L), fixture.rows(owner).map { it.attempts })
        assertEquals(listOf("delivered", "delivered"), fixture.rows(owner).map { it.deliveryState })
    }

    private suspend fun S318FormalChatToolLoopFixture.assertNoAdmission(owner: RuntimeTaskGeneration) {
        assertTrue(fixture.rows(owner).isEmpty())
        assertTrue(fixture.host().inbox(sessionId, owner).isEmpty())
        fixture.assertNoLiveParent(owner)
    }

    private suspend fun S318FormalChatToolLoopFixture.approveChild(peer: MockWebServer, seen: Int) = ticket().also {
        assertEquals("tool $TOOL for APP", it.reviewText)
        assertEquals(300_000L, it.binding.budget.durationMillis)
        assertEquals(seen, peer.requestCount)
        assertTrue(fixture.rows(it.address.task).isEmpty())
        assertTrue(approve(it))
    }

    private suspend fun assertChildResponse(
        peer: MockWebServer,
        model: com.deepstudent.features.chat.api.ChatGenerationModel,
        task: String,
    ) = assertS322Child(peer.s318Request(model) { assertNull(it) }, task)

    private fun checkContinuation(body: JsonValue.Object): List<JsonValue.Object> {
        val results = body.s322Messages().filter { it["role"] == JsonValue.text("tool") }
        assertEquals(listOf(A, B).map(JsonValue::text), results.map { it["tool_call_id"] })
        val envelopes = results.map { JsonValue.parseObject((it["content"] as JsonValue.Text).value) }
        assertEquals(listOf("completed", "failed").map(JsonValue::text), envelopes.map { it["status"] })
        assertEquals(JsonValue.text(OUTPUT), envelopes[0]["final_output"])
        assertEquals(JsonValue.text("worker_failed"), envelopes[1]["error"])
        return envelopes
    }

    private fun assertAdvertised(body: JsonValue.Object) {
        assertTrue(JsonValue.text(TOOL) in body.s322ToolNames())
        assertTrue(JsonValue.text("builtin-workspace_propose_edit") in body.s322ToolNames())
    }

    private fun task(value: String) = S322FormalSubagentFrames.task(value)
    private fun parentStop() = s318Sse(S322FormalSubagentFrames.stop("synthetic parent response", 3, 1))
}
