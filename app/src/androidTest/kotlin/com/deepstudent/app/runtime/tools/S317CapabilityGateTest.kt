package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class S317CapabilityGateTest {
    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
    }

    @Test fun approvedAddRunsOnceAfterRealLedgerApproval(): Unit = runBlocking {
        val fixture = fixture()
        try {
            val calls = AtomicInteger()
            val result = CompletableDeferred<ToolDispatchResult>()
            val controller = fixture.start(
                RuntimeTaskHandler { context, _ ->
                    result.complete(fixture.dispatch(fixture.dispatcher(fixture.countingAdd(calls)), context))
                },
            )
            val ticket = fixture.ticket()
            assertTicketTarget(fixture, ticket, RuntimeState.WAITING_APPROVAL)
            assertEquals(0, calls.get())
            assertEquals("APP", ticket.binding.target.value)
            assertEquals(Process.myUid(), ticket.binding.uid)
            assertEquals("tool.none", ticket.binding.resource.value)
            assertEquals(8_000L, ticket.binding.budget.durationMillis)
            assertEquals(65_536, ticket.binding.budget.outputBytes)
            assertTrue(Regex("[0-9a-f]{64}").matches(ticket.binding.fingerprint))
            assertTrue(ticket.binding.caller.value.startsWith("caller.chat."))
            assertTrue(ticket.operation.value.startsWith("tools.invoke."))

            assertTrue(fixture.broker.decide(ticket.address, true))
            assertEquals(ToolDispatchResult.Success(JsonValue.obj("sum" to JsonValue.integer(3)), false), result.awaitWithin())
            assertEquals(1, calls.get())
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(controller).state)

            assertApprovalRow(fixture, ticket, RuntimeApprovalState.APPROVED)
            assertEquals(
                listOf(ticket.operation.value, "APPROVED", "authorized", "returned"),
                fixture.auditCodes(ticket.address.task),
            )
            assertFalse(fixture.broker.decide(ticket.address, true))
        } finally {
            fixture.close()
        }
    }

    @Test fun denialAndExpiryRunNoHandlerAndKeepTheLoopAlive(): Unit = runBlocking {
        val denied = fixture()
        try {
            val calls = AtomicInteger()
            val result = CompletableDeferred<ToolDispatchResult>()
            val returned = CompletableDeferred<Unit>()
            val continueLatch = CompletableDeferred<Unit>()
            val controller = denied.start(
                RuntimeTaskHandler { context, _ ->
                    result.complete(denied.dispatch(denied.dispatcher(denied.countingAdd(calls)), context))
                    returned.complete(Unit)
                    continueLatch.await()
                },
            )
            val ticket = denied.ticket()
            assertTicketTarget(denied, ticket, RuntimeState.WAITING_APPROVAL)
            assertTrue(denied.broker.decide(ticket.address, false))
            assertEquals(ToolDispatchResult.Failure("DENIED"), result.awaitWithin())
            returned.awaitWithin()
            assertEquals(0, calls.get())
            assertEquals(RuntimeState.RUNNING, denied.ledger.snapshot(denied.taskId)?.state)
            denied.ticketCleared()
            assertApprovalRow(denied, ticket, RuntimeApprovalState.DENIED)
            assertEquals(
                listOf(ticket.operation.value, "DENIED", "denied"),
                denied.auditCodes(ticket.address.task),
            )
            assertFalse(denied.broker.decide(ticket.address, true))
            continueLatch.complete(Unit)
            assertEquals(RuntimeState.COMPLETED, denied.terminal(controller).state)
        } finally {
            denied.close()
        }

        val expired = fixture(confirmationMillis = 150)
        try {
            val calls = AtomicInteger()
            val result = CompletableDeferred<ToolDispatchResult>()
            val controller = expired.start(
                RuntimeTaskHandler { context, _ ->
                    result.complete(expired.dispatch(expired.dispatcher(expired.countingAdd(calls)), context))
                },
            )
            val ticket = expired.ticket()
            assertEquals(ToolDispatchResult.Failure("EXPIRED"), result.awaitWithin())
            assertEquals(0, calls.get())
            expired.ticketCleared()
            assertApprovalRow(expired, ticket, RuntimeApprovalState.CANCELLED)
            assertEquals(
                listOf(ticket.operation.value, "CANCELLED", "expired"),
                expired.auditCodes(ticket.address.task),
            )
            assertFalse(expired.broker.decide(ticket.address, true))
            assertEquals(RuntimeState.COMPLETED, expired.terminal(controller).state)
        } finally {
            expired.close()
        }
    }

    @Test fun revokeDuringApprovalCancelsAsInterruptedWithoutAuthorized(): Unit = runBlocking {
        val fixture = fixture()
        try {
            val calls = AtomicInteger()
            val cancelled = CompletableDeferred<Boolean>()
            val controller = fixture.start(
                RuntimeTaskHandler { context, _ ->
                    try {
                        fixture.dispatch(fixture.dispatcher(fixture.countingAdd(calls)), context)
                    } catch (failure: CancellationException) {
                        cancelled.complete(true)
                        throw failure
                    }
                },
            )
            val ticket = fixture.ticket()
            assertTicketTarget(fixture, ticket, RuntimeState.WAITING_APPROVAL)
            val epochBefore = fixture.epochs.current(fixture.taskId).task
            assertTrue(fixture.broker.revoke(ticket.address.task))
            assertEquals(epochBefore + 1, fixture.epochs.current(fixture.taskId).task)
            assertEquals(RuntimeState.INTERRUPTED, fixture.terminal(controller).state)
            assertTrue(withTimeout(5_000) { cancelled.await() })
            assertEquals(0, calls.get())
            fixture.ticketCleared()
            assertApprovalRow(fixture, ticket, RuntimeApprovalState.CANCELLED)
            assertFalse(fixture.broker.decide(ticket.address, true))
            assertEquals(
                listOf(ticket.operation.value, "revoked", "CANCELLED", "cancelled"),
                fixture.auditCodes(ticket.address.task),
            )
        } finally {
            fixture.close()
        }
    }

    @Test fun approvedExecutionTimeoutStartsOnceAndSettles(): Unit = runBlocking {
        val fixture = fixture(durationMillis = 200)
        try {
            val started = AtomicInteger()
            val finalized = CompletableDeferred<Unit>()
            val handler = ToolHandler {
                started.incrementAndGet()
                try {
                    delay(10_000)
                    ToolHandlerResult.Success(JsonValue.obj("sum" to JsonValue.integer(0)))
                } finally {
                    finalized.complete(Unit)
                }
            }
            val result = CompletableDeferred<ToolDispatchResult>()
            val controller = fixture.start(
                RuntimeTaskHandler { context, _ ->
                    result.complete(fixture.dispatch(fixture.dispatcher(handler), context))
                },
            )
            val ticket = fixture.ticket()
            assertTrue(fixture.broker.decide(ticket.address, true))
            assertEquals(ToolDispatchResult.Failure("EXECUTION_TIMEOUT"), result.awaitWithin())
            assertEquals(1, started.get())
            withTimeout(5_000) { finalized.await() }
            fixture.ticketCleared()
            assertApprovalRow(fixture, ticket, RuntimeApprovalState.APPROVED)
            assertFalse(fixture.broker.decide(ticket.address, true))
            assertEquals(
                listOf(ticket.operation.value, "APPROVED", "authorized", "execution_timeout"),
                fixture.auditCodes(ticket.address.task),
            )
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(controller).state)
        } finally {
            fixture.close()
        }
    }

    private suspend fun assertTicketTarget(fixture: S317CapabilityFixture, ticket: CapabilityTicket, state: RuntimeState) {
        val snapshot = fixture.ledger.snapshot(fixture.taskId)
        assertNotNull(snapshot)
        assertEquals(state, snapshot!!.state)
        assertEquals(fixture.taskId, ticket.address.task.taskId)
        assertEquals(snapshot.ownership.generation, ticket.address.task.generation)
    }

    private suspend fun assertApprovalRow(fixture: S317CapabilityFixture, ticket: CapabilityTicket, state: RuntimeApprovalState) {
        val rows = fixture.ledger.approvals(ticket.address.task, null, 10)
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals(ticket.address.id, row.id)
        assertEquals(ticket.operation, row.operation)
        assertEquals(ticket.binding, row.binding)
        assertEquals(state, row.state)
    }

    private fun fixture(confirmationMillis: Long = 8_000, durationMillis: Long = 8_000): S317CapabilityFixture =
        S317CapabilityFixture(s317DeviceTempDirectory("s317-gate-"), confirmationMillis, durationMillis)

    private suspend fun <T> CompletableDeferred<T>.awaitWithin(): T = withTimeout(10_000) { await() }
}
