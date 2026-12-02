package com.deepstudent.app.runtime.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.tools.S321FormalPtcFrames.CALL_ADD
import com.deepstudent.app.runtime.tools.S321FormalPtcFrames.PAGE_LIMIT
import com.deepstudent.app.runtime.tools.S321FormalPtcFrames.RUN_ID
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.backend.ScriptTerminalState
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch

@RunWith(AndroidJUnit4::class)
class S321FormalPtcDeviceTest {
    private lateinit var fixture: S321FormalPtcDeviceFixture

    @Before fun isolatedApp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.deepstudent.app.s2device", target.packageName)
        fixture = S321FormalPtcDeviceFixture(DstuApplication.from(target))
    }

    @Test fun approvedChatPtcRunsQuickJsAndPagesSealedResult(): Unit = runBlocking {
        fixture.withEnabled {
            val sealed = SealedPtcFixture()
            val beginPages = responseGate()
            val beginSibling = responseGate()
            val primary = pagingPeer(sealed, beginPages)
            val sibling = peer(
                { beginSibling.awaitS318Response(S321FormalPtcFrames.read(sealed.handle, 0, SIBLING_READ)) },
                S321FormalPtcFrames::stop,
            )
            val primaryModel = model(primary)
            val siblingModel = model(sibling, name = "gpt-4.1-mini")
            submit(primaryModel, siblingModel)
            primary.s321Request(primaryModel)
            sibling.s321Request(siblingModel)
            val outer = approveRun(primary)
            val inner = fixture.childTicket(outer.address.task.taskId)
            assertEquals(1, primary.requestCount)
            assertTrue(committedToolIds().isEmpty())
            assertTrue(approve(inner))
            val run = primary.s321Request(primaryModel).s321Result(RUN_ID)
            assertEquals(JsonValue.bool(true), run["result_materialized"])
            assertEquals(sealed.handle, run["object_handle"])
            assertEquals(JsonValue.integer(sealed.expected.size.toLong()), run["result_bytes"])
            assertNull(run["preview"])
            assertNull(run["attachment_id"])
            assertRunReceipt(sealed, inner)

            beginSibling.countDown()
            assertUnknownRead(sibling, siblingModel, SIBLING_READ)
            beginPages.countDown()
            assertPages(primary, primaryModel, sealed)
            assertUnknownRead(primary, primaryModel, UNKNOWN_READ)
            val parent = await(RuntimeState.COMPLETED)
            assertEquals(sealed.offsets.size.toULong() + 3uL, budget(primaryModel)?.toolCalls)
            assertEquals(1uL, budget(siblingModel)?.toolCalls)
            val expected = setOf(RUN_ID, SIBLING_READ, UNKNOWN_READ) + sealed.offsets.indices.map(::pageId)
            assertEquals(expected, committedToolIds().toSet())
            assertEquals(expected.size, committedToolIds().size)
            assertEquals(listOf("success"), factStates(parent))
            fixture.assertNoLiveTickets(parent, inner.address.task)
        }
    }

    @Test fun budgetAndWhitelistAreFencedInActualChat(): Unit = runBlocking {
        assertParentBudgetDenied()
        assertScriptDenied("$CALL_ADD; $CALL_ADD; 'unreachable';", ScriptFailureKind.TOOL_CALL_LIMIT, true)
        assertScriptDenied(
            "try { call('synthetic-unsupported', {}); } catch (e) {} 'unreachable';",
            ScriptFailureKind.POLICY_VIOLATION,
            false,
        )
    }

    @Test fun parentCancelSettlesInFlightPtcWithoutObject(): Unit = runBlocking {
        fixture.withEnabled {
            val peer = peer({ s318Sse(S321FormalPtcFrames.run("$CALL_ADD; '🧪文'.repeat(5000);")) })
            val model = model(peer)
            submit(model)
            peer.s321Request(model)
            val outer = approveRun(peer)
            val inner = fixture.childTicket(outer.address.task.taskId)
            assertEquals(listOf(inner.address.task.taskId), fixture.children(outer.address.task.taskId))
            cancel()
            val parent = await(RuntimeState.CANCELLED)
            fixture.settled(parent.taskId, RuntimeState.CANCELLED)
            val receipt = fixture.receipt(inner.address.task, RuntimeState.CANCELLED)
            assertEquals(ScriptTerminalState.CANCELLED, receipt.state)
            assertEquals(ScriptFailureKind.CANCELLED, receipt.failure?.kind)
            assertNull(receipt.result)
            assertApprovalRows(parent, outer to RuntimeApprovalState.APPROVED)
            assertApprovalRows(inner.address.task, inner to RuntimeApprovalState.CANCELLED)
            fixture.assertNoLiveTickets(parent, inner.address.task)
            assertFalse(approve(inner))
            assertTrue(committedToolIds().isEmpty())
            assertEquals(listOf("cancelled"), factStates(parent))
            assertEquals(1, peer.requestCount)
        }
    }

    private suspend fun S318FormalChatToolLoopFixture.approveRun(peer: MockWebServer): CapabilityTicket = ticket().also { outer ->
        assertEquals("tool builtin-ptc_run for APP", outer.reviewText)
        assertEquals(300_000L, outer.binding.budget.durationMillis)
        assertTrue(fixture.children(outer.address.task.taskId).isEmpty())
        assertTrue(committedToolIds().isEmpty())
        assertEquals(1, peer.requestCount)
        assertTrue(approve(outer))
    }

    private suspend fun S318FormalChatToolLoopFixture.assertRunReceipt(sealed: SealedPtcFixture, inner: CapabilityTicket) {
        val fact = fixture.receipt(inner.address.task, RuntimeState.COMPLETED)
        assertEquals(ScriptTerminalState.COMPLETED, fact.state)
        assertEquals(1, fact.callsUsed)
        assertEquals(S316BuiltinToolCatalog.ADD, fact.trace.single().tool)
        assertTrue(fact.trace.single().ok)
        assertEquals(sealed.handle, (fact.result as JsonValue.Object)["object_handle"])
        assertApprovalRows(inner.address.task, inner to RuntimeApprovalState.APPROVED)
    }

    private suspend fun S318FormalChatToolLoopFixture.assertUnknownRead(peer: MockWebServer, model: ChatGenerationModel, id: String) {
        val read = ticket()
        assertEquals("tool builtin-ptc_object_read for APP", read.reviewText)
        assertTrue(approve(read))
        assertEquals(JsonValue.text("PTC_OBJECT_NOT_FOUND"), peer.s321Request(model).s321Result(id)["error"])
    }

    private suspend fun S318FormalChatToolLoopFixture.assertPages(
        peer: MockWebServer,
        model: ChatGenerationModel,
        sealed: SealedPtcFixture,
    ) {
        val reconstructed = ByteArrayOutputStream()
        for ((index, offset) in sealed.offsets.withIndex()) {
            val read = ticket()
            assertEquals("tool builtin-ptc_object_read for APP", read.reviewText)
            assertTrue(approve(read))
            val page = peer.s321Request(model).s321Result(pageId(index))
            val next = sealed.offsets.getOrNull(index + 1) ?: sealed.expected.size
            assertEquals(JsonValue.integer(offset.toLong()), page["offset"])
            assertEquals(JsonValue.integer(next.toLong()), page["next_offset"])
            assertEquals(JsonValue.integer(sealed.expected.size.toLong()), page["total_size"])
            assertEquals(sealed.handle["sha256"], page["sha256"])
            assertEquals(JsonValue.text("utf-8"), page["encoding"])
            assertEquals(JsonValue.bool(next == sealed.expected.size), page["eof"])
            val bytes = (page["content"] as JsonValue.Text).value.encodeToByteArray()
            assertEquals(next - offset, bytes.size)
            reconstructed.write(bytes)
        }
        assertArrayEquals(sealed.expected, reconstructed.toByteArray())
        assertEquals(sealed.handle["sha256"], JsonValue.text(Digests.sha256Hex(reconstructed.toByteArray())))
    }

    private suspend fun assertParentBudgetDenied() = fixture.withEnabled {
        val peer = peer({ s318Sse(S321FormalPtcFrames.run(CALL_ADD)) }, S321FormalPtcFrames::stop)
        val model = model(peer, maxToolCalls = 1uL)
        submit(model)
        peer.s321Request(model)
        val outer = approveRun(peer)
        assertError(peer, model, "CHAT_BUDGET_TOOL_CALLS")
        val parent = await(RuntimeState.COMPLETED)
        assertEquals(1uL, budget(model)?.toolCalls)
        assertEquals(emptyList<TaskId>(), fixture.children(parent.taskId))
        assertApprovalRows(parent, outer to RuntimeApprovalState.APPROVED)
        fixture.assertNoLiveTickets(parent)
    }

    private suspend fun assertScriptDenied(script: String, kind: ScriptFailureKind, approveInner: Boolean) = fixture.withEnabled {
        val peer = peer({ s318Sse(S321FormalPtcFrames.run(script)) }, S321FormalPtcFrames::stop)
        val model = model(peer)
        submit(model)
        peer.s321Request(model)
        val outer = approveRun(peer)
        val inner = if (approveInner) fixture.childTicket(outer.address.task.taskId).also { assertTrue(approve(it)) } else null
        assertError(peer, model, "PTC_${kind.name}")
        val parent = await(RuntimeState.COMPLETED)
        val child = fixture.settled(fixture.children(parent.taskId).single(), RuntimeState.FAILED)
        val fact = fixture.receipt(child, RuntimeState.FAILED)
        assertEquals(kind, fact.failure?.kind)
        assertEquals(if (approveInner) 1 else 0, fact.callsUsed)
        assertNull(fact.result)
        if (inner == null) assertApprovalRows(child) else assertApprovalRows(child, inner to RuntimeApprovalState.APPROVED)
        assertApprovalRows(parent, outer to RuntimeApprovalState.APPROVED)
        fixture.assertNoLiveTickets(parent, child)
    }

    private suspend fun S318FormalChatToolLoopFixture.assertError(peer: MockWebServer, model: ChatGenerationModel, code: String) {
        val result = peer.s321Request(model).s321Result(RUN_ID)
        assertEquals(JsonValue.obj("error" to JsonValue.text(code)), result)
        val tool = history().blocks.single { it.type == "mcp_tool" }
        assertEquals(RUN_ID, tool.storage.toolCallId)
        assertEquals(code, tool.details.error)
        assertEquals(result, tool.details.toolOutput)
    }

    private fun S318FormalChatToolLoopFixture.pagingPeer(sealed: SealedPtcFixture, beginPages: CountDownLatch): MockWebServer {
        val first: () -> MockResponse = { s318Sse(S321FormalPtcFrames.run(sealed.script)) }
        val pages = sealed.offsets.mapIndexed { index, offset ->
            val frames = S321FormalPtcFrames.read(sealed.handle, offset.toLong(), pageId(index))
            val reply: () -> MockResponse = { if (index == 0) beginPages.awaitS318Response(frames) else s318Sse(frames) }
            reply
        }
        val unseen = S321FormalPtcFrames.handle("not returned".encodeToByteArray())
        return peer(
            *(
                listOf(first) + pages + listOf(
                    { s318Sse(S321FormalPtcFrames.read(unseen, 0, UNKNOWN_READ)) },
                    S321FormalPtcFrames::stop,
                )
                ).toTypedArray(),
        )
    }

    private class SealedPtcFixture {
        private val prefix = "{\n  \"sum\": 3,\n  \"text\": \""
        private val first = PAGE_LIMIT - prefix.length - 1
        private val second = 3_150
        val expected = (prefix + "x".repeat(first) + "🧪" + "x".repeat(second) + "文\"\n}").encodeToByteArray()
        val handle = S321FormalPtcFrames.handle(expected)
        val script = "const approved = $CALL_ADD; ({sum: approved.output.sum, text: 'x'.repeat($first)+'🧪'+'x'.repeat($second)+'文'});"
        val offsets = buildList {
            var offset = 0
            while (offset < expected.size) {
                add(offset)
                offset = minOf(offset + PAGE_LIMIT, expected.size)
                while (offset < expected.size && expected[offset].toInt() and 0xc0 == 0x80) offset--
            }
        }
    }

    private companion object {
        const val SIBLING_READ = "ptc-other-variant"
        const val UNKNOWN_READ = "ptc-unissued"
        fun pageId(index: Int) = "ptc-page-$index"
    }
}
