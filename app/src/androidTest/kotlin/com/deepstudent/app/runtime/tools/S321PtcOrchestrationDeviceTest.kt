package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.backend.ScriptTerminalState
import com.deepstudent.services.script.data.SqlS321PtcReceiptStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class S321PtcOrchestrationDeviceTest {
    @Before
    fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
    }

    @Test
    fun nativeApprovedToolMaterializesAndPagesAfterReopen(): Unit = runBlocking {
        S321PtcOrchestrationFixture().use { fixture ->
            val runtime = fixture.start(
                """
                const approved = call("builtin-script_add", {a:1,b:2});
                ({sum: approved.output.sum, text: "🧪文".repeat(5000)});
                """.trimIndent(),
            )
            val ticket = fixture.ticket()
            assertAppTicket(fixture, ticket)
            assertTrue(fixture.broker.decide(ticket.address, true))
            val snapshot = fixture.terminal(runtime)
            assertEquals(RuntimeState.COMPLETED, snapshot.state)
            assertEquals(1, fixture.calls.get())
            fixture.ticketCleared()
            fixture.reopened { store, db ->
                assertEquals(1L, objects(db))
                val receipt = requireNotNull(store.findReceipt(fixture.taskId, ticket.address.task.generation))
                assertEquals(snapshot.execution.businessFactId, receipt.factId)
                assertEquals(snapshot.execution.receipt, receipt.receipt)
                assertEquals(ScriptTerminalState.COMPLETED, receipt.state)
                assertEquals(1, receipt.callsUsed)
                assertEquals(S316BuiltinToolCatalog.ADD, receipt.trace.single().tool)
                assertTrue(receipt.trace.single().ok)
                assertTrue(Regex("sha256:[0-9a-f]{16}").matches(receipt.trace.single().argumentsHash))
                val result = receipt.result as JsonValue.Object
                assertEquals(JsonValue.bool(true), result["result_materialized"])
                assertNull(result["result"])
                val handle = result["object_handle"] as JsonValue.Object
                val expected = "{\n  \"sum\": 3,\n  \"text\": \"" + "🧪文".repeat(5_000) + "\"\n}"
                assertEquals(JsonValue.integer(expected.codePointCount(0, expected.length).toLong()), result["result_chars"])
                assertEquals(JsonValue.text(expected.substring(0, expected.offsetByCodePoints(0, 2_048))), result["preview"])
                val bytes = expected.toByteArray(Charsets.UTF_8)
                val sha256 = Digests.sha256Hex(bytes)
                assertEquals(JsonValue.text("ptc-result:$sha256"), handle["id"])
                assertEquals(JsonValue.integer(bytes.size.toLong()), result["result_bytes"])
                assertReassembled(store, ticket.address.task, handle, expected, sha256)
            }
        }
    }

    @Test
    fun budgetAndWhitelistHaveDurableReceipts(): Unit = runBlocking {
        S321PtcOrchestrationFixture().use { fixture ->
            val runtime = fixture.start(
                """
                call("builtin-script_add", {a:1,b:2});
                call("builtin-script_add", {a:3,b:4});
                "🧪文".repeat(5000);
                """.trimIndent(),
                maxCalls = 1,
            )
            val ticket = fixture.ticket()
            assertAppTicket(fixture, ticket)
            assertTrue(fixture.broker.decide(ticket.address, true))
            val snapshot = fixture.terminal(runtime)
            assertEquals(RuntimeState.FAILED, snapshot.state)
            assertEquals(1, fixture.calls.get())
            assertEquals(RuntimeApprovalState.APPROVED, fixture.ledger.approvals(ticket.address.task, null, 20).single().state)
            assertFailure(fixture, snapshot, ScriptFailureKind.TOOL_CALL_LIMIT, 1)
        }
        S321PtcOrchestrationFixture().use { fixture ->
            val runtime = fixture.start(
                """
                try { call("synthetic-unsupported", {}); } catch (e) {}
                "🧪文".repeat(5000);
                """.trimIndent(),
            )
            val snapshot = fixture.terminal(runtime)
            assertEquals(RuntimeState.FAILED, snapshot.state)
            assertEquals(0, fixture.calls.get())
            assertTrue(fixture.ledger.approvals(RuntimeTaskGeneration(fixture.taskId, snapshot.ownership.generation), null, 20).isEmpty())
            assertFailure(fixture, snapshot, ScriptFailureKind.POLICY_VIOLATION, 0)
        }
    }

    @Test
    fun parentCancellationSettlesWithoutObject(): Unit = runBlocking {
        S321PtcOrchestrationFixture().use { fixture ->
            val runtime = fixture.start(
                """
                call("builtin-script_add", {a:1,b:2});
                "🧪文".repeat(5000);
                """.trimIndent(),
            )
            val ticket = fixture.ticket()
            assertAppTicket(fixture, ticket)
            assertTrue(runtime.cancelIfGeneration(fixture.taskId, ticket.address.task.generation) is RuntimeCancelResult.Requested)
            val snapshot = fixture.terminal(runtime)
            assertEquals(RuntimeState.CANCELLED, snapshot.state)
            assertEquals(0, fixture.calls.get())
            fixture.ticketCleared()
            val settlement = fixture.ledger.approvals(ticket.address.task, null, 20).single()
            assertEquals(RuntimeApprovalState.CANCELLED, settlement.state)
            assertEquals(ticket.binding, settlement.binding)
            assertFalse(fixture.broker.decide(ticket.address, true))
            assertFailure(fixture, snapshot, ScriptFailureKind.CANCELLED, 1)
        }
    }

    private suspend fun assertAppTicket(fixture: S321PtcOrchestrationFixture, ticket: CapabilityTicket) {
        assertEquals(fixture.taskId, ticket.address.task.taskId)
        assertEquals("APP", ticket.binding.target.value)
        assertEquals(Process.myUid(), ticket.binding.uid)
        assertEquals(RuntimeState.WAITING_APPROVAL, fixture.ledger.snapshot(fixture.taskId)?.state)
        assertEquals(0, fixture.calls.get())
        assertEquals(RuntimeApprovalState.PENDING, fixture.ledger.approvals(ticket.address.task, null, 20).single().state)
    }

    private suspend fun assertFailure(
        fixture: S321PtcOrchestrationFixture,
        snapshot: RuntimeSnapshot,
        failure: ScriptFailureKind,
        calls: Int,
    ) = fixture.reopened { store, db ->
        val receipt = requireNotNull(store.findReceipt(fixture.taskId, snapshot.ownership.generation))
        val expected = if (failure == ScriptFailureKind.CANCELLED) ScriptTerminalState.CANCELLED else ScriptTerminalState.FAILED
        assertEquals(expected, receipt.state)
        assertEquals(failure, receipt.failure?.kind)
        assertEquals(calls, receipt.callsUsed)
        assertEquals(snapshot.execution.businessFactId, receipt.factId)
        assertEquals(snapshot.execution.receipt, receipt.receipt)
        assertNull(receipt.result)
        assertEquals(0L, objects(db))
    }

    private fun assertReassembled(
        store: SqlS321PtcReceiptStore,
        scope: RuntimeTaskGeneration,
        handle: JsonValue.Object,
        expected: String,
        sha256: String,
    ) {
        val total = expected.toByteArray(Charsets.UTF_8).size.toLong()
        val result = StringBuilder()
        var offset = 0L
        while (offset < total) {
            val page = requireNotNull(readPage(store, scope, handle, offset, 513))
            assertEquals(JsonValue.integer(offset), page["offset"])
            assertEquals(JsonValue.integer(total), page["total_size"])
            assertEquals(JsonValue.text("utf-8"), page["encoding"])
            assertEquals(JsonValue.text(sha256), page["sha256"])
            val next = (page["next_offset"] as JsonValue.Number).asLongOrNull()!!
            val content = (page["content"] as JsonValue.Text).value
            assertEquals(next - offset, content.toByteArray(Charsets.UTF_8).size.toLong())
            assertTrue(next > offset)
            assertEquals(JsonValue.bool(next == total), page["eof"])
            result.append(content)
            offset = next
        }
        assertEquals(expected, result.toString())
        assertEquals(sha256, Digests.sha256HexUtf8(result.toString()))
        assertNull(readPage(store, scope.copy(taskId = TaskId.parse("s321-other-task")), handle))
        assertNull(readPage(store, scope.copy(generation = scope.generation + 1), handle))
        val emoji = expected.substringBefore("🧪").toByteArray(Charsets.UTF_8).size.toLong()
        assertThrows(IllegalArgumentException::class.java) { readPage(store, scope, handle, emoji + 1) }
        val terminal = requireNotNull(readPage(store, scope, handle, total + 1))
        assertEquals(readPage(store, scope, handle, total), terminal)
        assertEquals(JsonValue.text(""), terminal["content"])
        assertEquals(JsonValue.bool(true), terminal["eof"])
        assertEquals(JsonValue.integer(total), terminal["next_offset"])
    }

    private fun objects(db: SqlDatabase): Long = db.query("SELECT COUNT(*) FROM s321_ptc_results") { it.long(0) }.single()

    private fun readPage(
        store: SqlS321PtcReceiptStore,
        scope: RuntimeTaskGeneration,
        handle: JsonValue.Object,
        offset: Long = 0,
        limit: Int = 8192,
    ): JsonValue.Object? = store.readPage(scope.taskId, scope.generation, handle, offset, limit)
}
