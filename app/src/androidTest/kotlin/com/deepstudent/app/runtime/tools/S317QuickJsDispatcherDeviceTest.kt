package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.engines.quickjs.QuickJsScriptEngine
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.TaskCursor
import com.deepstudent.services.script.backend.ScriptTerminalState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class S317QuickJsDispatcherDeviceTest {
    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
    }

    @Test fun nativeTwoAddsUseDistinctApprovedTickets(): Unit = runBlocking {
        val fixture = S317ScriptFixture(s317DeviceTempDirectory("s317-quickjs-"))
        try {
            val broker = fixture.broker()
            val calls = AtomicInteger()
            val handler = fixture.handler(QuickJsScriptEngine(), fixture.dispatcher(fixture.countingAdd(calls)), broker)
            val source = """
                const first = call("builtin-script_add", {a:1,b:2});
                const second = call("builtin-script_add", {a:5,b:6});
                ({sums: [first.output.sum, second.output.sum]});
            """.trimIndent()
            val controller = fixture.start(
                handler,
                JsonValue.obj(
                    "script" to JsonValue.text(source),
                    "maxCalls" to JsonValue.integer(2),
                    "wallTimeMillis" to JsonValue.integer(20_000),
                ),
            )

            val first = fixture.ticket(broker)
            assertEquals(RuntimeState.WAITING_APPROVAL, fixture.snapshot()?.state)
            assertEquals(0, calls.get())
            assertEquals(fixture.taskId, first.address.task.taskId)
            assertEquals("APP", first.binding.target.value)
            assertEquals(Process.myUid(), first.binding.uid)
            assertTrue(first.binding.caller.value.startsWith("caller.script."))
            assertTrue(FINGERPRINT.matches(first.binding.fingerprint))
            val firstPending = fixture.approvals(first.address.task).single()
            assertEquals(first.address.id, firstPending.id)
            assertEquals(RuntimeApprovalState.PENDING, firstPending.state)
            assertTrue(broker.decide(first.address, true))

            val second = withTimeout(5_000) {
                broker.pending().first { it.size == 1 && it.single().address.id != first.address.id }.single()
            }
            assertEquals(RuntimeState.WAITING_APPROVAL, fixture.snapshot()?.state)
            assertEquals(1, calls.get())
            assertEquals(first.address.task, second.address.task)
            assertNotEquals(first.address.id, second.address.id)
            assertEquals("APP", second.binding.target.value)
            assertEquals(Process.myUid(), second.binding.uid)
            assertEquals(first.binding.caller, second.binding.caller)
            assertTrue(FINGERPRINT.matches(second.binding.fingerprint))
            assertNotEquals(first.binding.fingerprint, second.binding.fingerprint)
            assertFalse(broker.decide(first.address, true))
            assertEquals(
                mapOf(first.address.id to RuntimeApprovalState.APPROVED, second.address.id to RuntimeApprovalState.PENDING),
                fixture.approvals(first.address.task).associate { it.id to it.state },
            )
            assertTrue(broker.decide(second.address, true))

            val snapshot = fixture.terminal(controller)
            assertEquals(RuntimeState.COMPLETED, snapshot.state)
            assertEquals(2, calls.get())
            fixture.ticketCleared(broker)
            assertFalse(broker.decide(second.address, true))
            val rows = fixture.approvals(first.address.task)
            val audit = fixture.ledger.audit(first.address.task, TaskCursor.ZERO, 50)
            assertEquals(2, rows.size)
            assertEquals(8, audit.size)
            for (ticket in listOf(first, second)) {
                val row = rows.single { it.id == ticket.address.id }
                assertEquals(RuntimeApprovalState.APPROVED, row.state)
                assertEquals(ticket.operation, row.operation)
                assertEquals(ticket.binding, row.binding)
                assertEquals(
                    listOf(ticket.operation.value, "APPROVED", "authorized", "returned"),
                    audit.filter { it.id.value.startsWith(ticket.address.id.value) }.map { it.code.value },
                )
            }

            val receipt = requireNotNull(fixture.store.findReceipt(fixture.taskId, second.address.task.generation))
            assertEquals(snapshot.execution.businessFactId, receipt.factId)
            assertEquals(ScriptTerminalState.COMPLETED, receipt.state)
            assertEquals(2, receipt.trace.size)
            assertTrue(receipt.trace.all { it.ok })
            assertEquals(
                JsonValue.obj("sums" to JsonValue.array(listOf(JsonValue.integer(3), JsonValue.integer(11)))),
                receipt.result,
            )
        } finally {
            fixture.close()
        }
    }

    @Test fun nativeDeniedAddReturnsWithoutExecutingTheTool(): Unit = runBlocking {
        val fixture = S317ScriptFixture(s317DeviceTempDirectory("s317-quickjs-"))
        try {
            val broker = fixture.broker()
            val calls = AtomicInteger()
            val handler = fixture.handler(QuickJsScriptEngine(), fixture.dispatcher(fixture.countingAdd(calls)), broker)
            val source = """
                const denied = call("builtin-script_add", {a:1,b:2});
                ({ok: denied.ok, error: denied.error});
            """.trimIndent()
            val controller = fixture.start(
                handler,
                JsonValue.obj(
                    "script" to JsonValue.text(source),
                    "maxCalls" to JsonValue.integer(1),
                    "wallTimeMillis" to JsonValue.integer(20_000),
                ),
            )
            val ticket = fixture.ticket(broker)
            assertEquals(RuntimeState.WAITING_APPROVAL, fixture.snapshot()?.state)
            assertEquals(0, calls.get())
            assertEquals(fixture.taskId, ticket.address.task.taskId)
            assertEquals("APP", ticket.binding.target.value)
            assertEquals(Process.myUid(), ticket.binding.uid)
            assertTrue(ticket.binding.caller.value.startsWith("caller.script."))
            assertTrue(FINGERPRINT.matches(ticket.binding.fingerprint))
            assertEquals(RuntimeApprovalState.PENDING, fixture.approvals(ticket.address.task).single().state)
            assertTrue(broker.decide(ticket.address, false))

            val snapshot = fixture.terminal(controller)
            assertEquals(RuntimeState.COMPLETED, snapshot.state)
            assertEquals(0, calls.get())
            fixture.ticketCleared(broker)
            assertFalse(broker.decide(ticket.address, true))
            val row = fixture.approvals(ticket.address.task).single()
            assertEquals(ticket.address.id, row.id)
            assertEquals(RuntimeApprovalState.DENIED, row.state)
            assertEquals(ticket.operation, row.operation)
            assertEquals(ticket.binding, row.binding)
            assertEquals(listOf(ticket.operation.value, "DENIED", "denied"), fixture.auditCodes(ticket.address.task))

            val receipt = requireNotNull(fixture.store.findReceipt(fixture.taskId, ticket.address.task.generation))
            assertEquals(snapshot.execution.businessFactId, receipt.factId)
            assertEquals(ScriptTerminalState.COMPLETED, receipt.state)
            assertEquals(
                JsonValue.obj("ok" to JsonValue.bool(false), "error" to JsonValue.text("tool call failed")),
                receipt.result,
            )
            assertFalse(receipt.trace.single().ok)
            assertEquals("DENIED: tool call failed", receipt.trace.single().error)
        } finally {
            fixture.close()
        }
    }

    private companion object {
        val FINGERPRINT = Regex("[0-9a-f]{64}")
    }
}
