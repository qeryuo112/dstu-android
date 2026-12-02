package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptTerminalState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class S321PtcChildTasksTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun approvedNestedPureCallSealsAndReadsOwnedResult() = runBlocking {
        S321PtcChildTasksFixture(folder.newFolder()).use { fixture ->
            val result = CompletableDeferred<ScriptReceipt>()
            val parent = fixture.startParent { context ->
                result.complete(fixture.runChild(context, "approved-call", S321PtcChildTasksFixture.addScript))
            }
            val ticket = fixture.ticket()
            val child = ticket.address.task
            assertNotEquals(parent, child.taskId)
            assertEquals(RuntimeState.RUNNING, fixture.snapshot(parent).state)
            assertEquals(RuntimeState.WAITING_APPROVAL, fixture.snapshot(child.taskId).state)
            assertEquals("tool builtin-script_add for APP", ticket.reviewText)
            assertFalse(result.isCompleted)
            assertNull(fixture.addResult.get())
            assertNull(fixture.readReceipt(fixture.snapshot(child.taskId)))

            assertTrue(fixture.broker.decide(ticket.address, true))
            val receipt = withTimeout(5_000) { result.await() }
            val settled = fixture.terminal(child.taskId)
            assertEquals(RuntimeState.COMPLETED, settled.state)
            assertEquals(RuntimeApprovalState.APPROVED, fixture.approvals(child).single().state)
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(parent).state)
            assertEquals(JsonValue.integer(42), fixture.addResult.get())
            assertEquals("child must use the trusted ceiling", S321PtcChildTasksFixture.limits, fixture.engineLimits.get())
            assertEquals(ScriptTerminalState.COMPLETED, receipt.state)
            assertEquals(child.generation, receipt.generation)
            assertEquals(1, receipt.callsUsed)
            assertProjected(receipt, settled)
            val envelope = receipt.result as JsonValue.Object
            assertEquals(JsonValue.bool(true), envelope["result_materialized"])
            val handle = envelope["object_handle"] as JsonValue.Object
            val expected = "{\n  \"sum\": 42,\n  \"text\": ${JsonValue.text(S321PtcChildTasksFixture.unicode).literal()}\n}"
                .encodeToByteArray()
            assertPages(fixture, receipt, handle, expected)
            assertNull(fixture.readPage(receipt.copy(generation = receipt.generation + 1), handle, 0, 1_021))
        }
    }

    @Test
    fun cancelledParentSettlesChildAndReceiptWithoutObject() = runBlocking {
        S321PtcChildTasksFixture(folder.newFolder()).use { fixture ->
            val parent = fixture.startParent { context ->
                fixture.runChild(context, "cancelled-call", S321PtcChildTasksFixture.addScript)
                error("cancelled parent returned from run")
            }
            val ticket = fixture.ticket()
            val child = ticket.address.task
            assertNotEquals(parent, child.taskId)
            assertEquals(RuntimeState.WAITING_APPROVAL, fixture.snapshot(child.taskId).state)
            assertTrue(
                fixture.controller.cancelIfGeneration(
                    parent,
                    fixture.snapshot(parent).ownership.generation,
                ) is RuntimeCancelResult.Requested,
            )

            val parentAfter = fixture.terminal(parent)
            assertEquals(RuntimeState.CANCELLED, parentAfter.state)
            assertNull(parentAfter.ownership.ownerId)
            assertNull(parentAfter.ownership.leaseUntil)
            // By the time the parent settles, the child must already be finished (no extra waiting in the test).
            val childAfter = fixture.snapshot(child.taskId)
            assertEquals("parent exited while the child still owned an approval", RuntimeState.CANCELLED, childAfter.state)
            assertEquals(child.generation, childAfter.ownership.generation)
            val receipt = checkNotNull(fixture.readReceipt(childAfter))
            assertProjected(receipt, childAfter)
            assertEquals(ScriptTerminalState.CANCELLED, receipt.state)
            assertEquals(ScriptFailureKind.CANCELLED, receipt.failure?.kind)
            assertNull(receipt.result)
            assertNull(fixture.addResult.get())
            assertEquals(RuntimeApprovalState.CANCELLED, fixture.approvals(child).single().state)
            assertTrue(fixture.ledger.pendingCapabilities().isEmpty())
            assertFalse(fixture.broker.revoke(child))
        }
    }

    @Test
    fun staleParentOrConflictingIdentityCannotRunEngine() = runBlocking {
        S321PtcChildTasksFixture(folder.newFolder()).use { fixture ->
            val liveIdentity = CompletableDeferred<RuntimeSnapshot>()
            val ended = fixture.startParent { context -> liveIdentity.complete(fixture.snapshot(context.taskId)) }
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(ended).state)
            val staleChild = fixture.submitFromParent(liveIdentity.await(), S321PtcChildTasksFixture.scalarScript)
            val stale = fixture.terminal(staleChild)
            assertEquals("ended parent must prevent entry to the engine", 0, fixture.executions.get())
            assertEquals(RuntimeState.FAILED, stale.state)
            val staleReceipt = checkNotNull(fixture.readReceipt(stale))
            assertProjected(staleReceipt, stale)
            assertEquals(ScriptFailureKind.POLICY_VIOLATION, staleReceipt.failure?.kind)
            assertEquals("PTC_PARENT_STALE", staleReceipt.failure?.message)
            assertNull(staleReceipt.result)

            assertReusesOnlySameInput(fixture)
        }
    }

    private suspend fun assertReusesOnlySameInput(fixture: S321PtcChildTasksFixture) {
        val firstReceipt = CompletableDeferred<ScriptReceipt>()
        val replayedReceipt = CompletableDeferred<ScriptReceipt>()
        val conflict = CompletableDeferred<Throwable?>()
        val source = S321PtcChildTasksFixture.scalarScript
        val parent = fixture.startParent { context ->
            firstReceipt.complete(fixture.runChild(context, "stable-call", source))
            replayedReceipt.complete(fixture.runChild(context, "stable-call", source))
            val changed = JsonValue.Object.Builder().put("script", "43").build()
            conflict.complete(runCatching { fixture.runChild(context, "stable-call", changed) }.exceptionOrNull())
        }
        assertEquals(RuntimeState.COMPLETED, fixture.terminal(parent).state)
        val first = firstReceipt.await()
        val replayed = replayedReceipt.await()
        assertEquals(ScriptTerminalState.COMPLETED, first.state)
        assertEquals(first, replayed)
        assertProjected(first, fixture.snapshot(first.taskId))
        assertEquals(first, fixture.readReceipt(fixture.snapshot(first.taskId)))
        val rejection = conflict.await()
        assertTrue("same key with different arguments must be rejected", rejection is IllegalStateException)
        assertEquals("task dedupe conflict", rejection?.message)
        assertEquals(1, fixture.executions.get())
    }

    private fun assertProjected(receipt: ScriptReceipt, snapshot: RuntimeSnapshot) {
        assertNull(snapshot.ownership.ownerId)
        assertNull(snapshot.ownership.leaseUntil)
        assertEquals(receipt.taskId, snapshot.taskId)
        assertEquals(receipt.generation, snapshot.ownership.generation)
        assertEquals(receipt.factId, snapshot.execution.businessFactId)
        assertEquals(receipt.receipt, snapshot.execution.receipt)
    }

    private suspend fun assertPages(
        fixture: S321PtcChildTasksFixture,
        receipt: ScriptReceipt,
        handle: JsonValue.Object,
        expected: ByteArray,
    ) {
        val output = ByteArrayOutputStream()
        val sha = JsonValue.text(Digests.sha256Hex(expected))
        assertEquals(sha, handle["sha256"])
        assertEquals(JsonValue.integer(expected.size.toLong()), handle["size_bytes"])
        var offset = 0L
        while (offset < expected.size) {
            val page = checkNotNull(fixture.readPage(receipt, handle, offset, 1_021))
            assertEquals(sha, page["sha256"])
            assertEquals(JsonValue.integer(expected.size.toLong()), page["total_size"])
            assertEquals(JsonValue.integer(offset), page["offset"])
            val next = checkNotNull((page["next_offset"] as JsonValue.Number).asLongOrNull())
            assertTrue(next > offset && next <= expected.size)
            assertEquals(JsonValue.bool(next == expected.size.toLong()), page["eof"])
            output.write((page["content"] as JsonValue.Text).value.encodeToByteArray())
            offset = next
        }
        val actual = output.toByteArray()
        assertArrayEquals(expected, actual)
        assertEquals(sha, JsonValue.text(Digests.sha256Hex(actual)))
    }
}
