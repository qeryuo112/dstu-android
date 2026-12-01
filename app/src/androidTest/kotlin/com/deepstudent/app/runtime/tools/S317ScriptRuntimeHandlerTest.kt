package com.deepstudent.app.runtime.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.script.api.ScriptEngine
import com.deepstudent.services.script.api.ScriptExecutionRequest
import com.deepstudent.services.script.api.ScriptExecutionResult
import com.deepstudent.services.script.api.ScriptExecutionStats
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.api.ScriptToolResult
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptTerminalState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class S317ScriptRuntimeHandlerTest {
    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
    }

    @Test fun twoScriptAddsUseSeparateTicketsAndAuditEach(): Unit = runBlocking {
        val fixture = fixture()
        val broker = fixture.broker()
        val calls = AtomicInteger()
        val handler = fixture.handler(TwoAddsEngine(), fixture.dispatcher(fixture.countingAdd(calls)), broker)
        try {
            val controller = fixture.start(handler, payload("two-adds"))
            val first = fixture.ticket(broker)
            assertEquals(RuntimeState.WAITING_APPROVAL, fixture.snapshot()?.state)
            assertEquals(0, calls.get())
            assertTrue(first.binding.caller.value.startsWith("caller.script."))
            assertTrue(Regex("[0-9a-f]{64}").matches(first.binding.fingerprint))
            assertApproval(fixture, first, RuntimeApprovalState.PENDING)

            assertTrue(broker.decide(first.address, true))
            val second = withTimeout(5_000) {
                broker.pending().first { it.size == 1 && it.single().address.id != first.address.id }.single()
            }
            assertEquals(1, calls.get())
            assertNotEquals(first.address.id, second.address.id)
            assertEquals(first.binding.caller, second.binding.caller)
            assertFalse(broker.decide(first.address, true))
            assertApproval(fixture, first, RuntimeApprovalState.APPROVED)
            assertApproval(fixture, second, RuntimeApprovalState.PENDING)

            assertTrue(broker.decide(second.address, true))
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(controller).state)
            assertEquals(2, calls.get())
            val receipt = pollReceipt(fixture, second.address.task)
            assertEquals(ScriptTerminalState.COMPLETED, receipt.state)
            assertEquals(2, receipt.trace.size)
            assertTrue(receipt.trace.all { it.ok })
            val sums = (receipt.result as JsonValue.Object)["sums"] as JsonValue.Array
            assertEquals(listOf(JsonValue.integer(3), JsonValue.integer(11)), sums.values)
            assertEquals(listOf(first.operation.value, "APPROVED", "authorized", "returned"), auditCodesFor(fixture, first))
            assertEquals(listOf(second.operation.value, "APPROVED", "authorized", "returned"), auditCodesFor(fixture, second))
            assertApproval(fixture, second, RuntimeApprovalState.APPROVED)
            awaitAcknowledged(fixture)
            assertTrue(fixture.store.pending(com.deepstudent.services.runtime.api.BusinessCompletionConsumers.RUNTIME, 10).isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test fun deniedScriptTicketIsScriptReadableFailure(): Unit = runBlocking {
        val fixture = fixture()
        val broker = fixture.broker()
        val calls = AtomicInteger()
        val handler = fixture.handler(SingleAddEngine(), fixture.dispatcher(fixture.countingAdd(calls)), broker)
        try {
            val controller = fixture.start(handler, payload("denied"))
            val ticket = fixture.ticket(broker)
            assertTrue(broker.decide(ticket.address, false))
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(controller).state)
            assertEquals(0, calls.get())
            assertApproval(fixture, ticket, RuntimeApprovalState.DENIED)
            assertEquals(listOf(ticket.operation.value, "DENIED", "denied"), fixture.auditCodes(ticket.address.task))
            val receipt = pollReceipt(fixture, ticket.address.task)
            assertEquals(ScriptTerminalState.COMPLETED, receipt.state)
            assertEquals(JsonValue.obj("ok" to JsonValue.bool(false), "code" to JsonValue.text("DENIED")), receipt.result)
            assertFalse(receipt.trace.single().ok)
            assertTrue(receipt.trace.single().error!!.contains("DENIED"))
            assertFalse(broker.decide(ticket.address, true))
        } finally {
            fixture.close()
        }
    }

    @Test fun cancelIfGenerationSettlesCancelledScriptAndRuntime(): Unit = runBlocking {
        val fixture = fixture()
        val gateStore = InterruptGateProjectionStore(fixture.ledger)
        val broker = fixture.broker(gateStore)
        val calls = AtomicInteger()
        val handler = fixture.handler(SingleAddEngine(), fixture.dispatcher(fixture.countingAdd(calls)), broker)
        try {
            val controller = fixture.start(handler, payload("cancel"))
            val ticket = fixture.ticket(broker)
            val result = controller.cancelIfGeneration(fixture.taskId, ticket.address.task.generation)
            assertTrue(result is com.deepstudent.services.runtime.api.RuntimeCancelResult.Requested)
            val snapshot = fixture.terminal(controller)
            assertEquals(RuntimeState.CANCELLED, snapshot.state)
            assertEquals(0, calls.get())

            val row = fixture.approvals(ticket.address.task).single { it.id == ticket.address.id }
            val audit = fixture.auditCodes(ticket.address.task)
            assertEquals(
                "worker=${gateStore.workerThreadReachedWrite} interrupt=${gateStore.sawInterrupt} " +
                    "writeThread=${gateStore.writeThread} writeInterrupted=${gateStore.writeInterrupted} " +
                    "failure=${gateStore.failure} audit=$audit",
                RuntimeApprovalState.CANCELLED,
                row.state,
            )
            assertEquals(ticket.operation, row.operation)
            assertEquals(ticket.binding, row.binding)
            assertEquals(listOf(ticket.operation.value, "CANCELLED", "cancelled"), audit)
            assertFalse(gateStore.workerThreadReachedWrite)
            assertFalse(gateStore.writeInterrupted)
            assertNull(gateStore.failure)

            val receipt = requireNotNull(fixture.store.findReceipt(fixture.taskId, ticket.address.task.generation))
            assertEquals(ScriptTerminalState.CANCELLED, receipt.state)
            assertEquals(snapshot.execution.businessFactId, receipt.factId)
            assertFalse(broker.decide(ticket.address, true))
        } finally {
            fixture.close()
        }
    }

    @Test fun brokerRevokeSettlesCancelledScriptAndRuntime(): Unit = runBlocking {
        val fixture = fixture()
        val broker = fixture.broker()
        val calls = AtomicInteger()
        val handler = fixture.handler(SingleAddEngine(), fixture.dispatcher(fixture.countingAdd(calls)), broker)
        try {
            val controller = fixture.start(handler, payload("revoke"))
            val ticket = fixture.ticket(broker)
            val epochBefore = fixture.epochs.current(fixture.taskId).task
            assertTrue(broker.revoke(ticket.address.task))
            assertEquals(epochBefore + 1, fixture.epochs.current(fixture.taskId).task)
            assertEquals(RuntimeState.CANCELLED, fixture.terminal(controller).state)
            assertEquals(0, calls.get())
            assertApproval(fixture, ticket, RuntimeApprovalState.CANCELLED)
            assertEquals(
                listOf(ticket.operation.value, "revoked", "CANCELLED", "cancelled"),
                fixture.auditCodes(ticket.address.task),
            )
            assertFalse(broker.decide(ticket.address, true))
            assertEquals(ScriptTerminalState.CANCELLED, pollReceipt(fixture, ticket.address.task).state)
        } finally {
            fixture.close()
        }
    }

    @Test fun wallTimeSettlementWaitsForApprovalCancellation(): Unit = runBlocking {
        val clock = TestMonotonicClock()
        val fixture = S317ScriptFixture(temp(), confirmationMillis = 8_000, monotonicClock = clock)
        val latch = LatchingProjectionStore(fixture.ledger)
        val broker = fixture.broker(latch)
        val observer = ObservingReceiptStore(fixture.store, fixture.ledger)
        val calls = AtomicInteger()
        val engine = WallTimeEngine()
        val handler = fixture.handler(engine, fixture.dispatcher(fixture.countingAdd(calls)), broker, observer)
        try {
            val controller = fixture.start(handler, payload("wall-time", wallTimeMillis = 1_000))
            val ticket = fixture.ticket(broker)
            assertEquals(RuntimeApprovalState.PENDING, fixture.approvals(ticket.address.task).single().state)

            clock.advanceMillis(1_000)
            withTimeout(5_000) { engine.wallTimeReceived.await() }
            withTimeout(5_000) { latch.settlementEntered.await() }
            assertEquals(0, calls.get())
            assertEquals(RuntimeApprovalState.PENDING, fixture.approvals(ticket.address.task).single().state)
            assertNull(withTimeoutOrNull(300) { observer.commitStarted.await() })
            assertNull(withTimeoutOrNull(300) { fixture.store.findReceipt(fixture.taskId, ticket.address.task.generation) })

            latch.release.complete(Unit)
            withTimeout(5_000) { observer.commitStarted.await() }
            withTimeout(5_000) { observer.commitFinished.await() }
            assertEquals(RuntimeApprovalState.CANCELLED, observer.approvalStateAtCommit)
            val receipt = pollReceipt(fixture, ticket.address.task)
            assertEquals(ScriptTerminalState.FAILED, receipt.state)
            assertEquals(ScriptFailureKind.WALL_TIME, receipt.failure?.kind)
            assertFalse(receipt.trace.single().ok)
            assertApproval(fixture, ticket, RuntimeApprovalState.CANCELLED)
            assertEquals(listOf(ticket.operation.value, "CANCELLED", "cancelled"), fixture.auditCodes(ticket.address.task))
            assertFalse(broker.decide(ticket.address, true))
            assertEquals(RuntimeState.FAILED, fixture.terminal(controller).state)
            assertEquals(0, calls.get())
        } finally {
            latch.release.complete(Unit)
            fixture.close()
        }
    }

    private fun fixture(): S317ScriptFixture = S317ScriptFixture(temp())

    private fun temp(): java.io.File = s317DeviceTempDirectory("s317-script-")

    private fun payload(script: String, wallTimeMillis: Long? = null): JsonValue {
        val builder = JsonValue.Object.Builder().put("script", script).put("maxCalls", 50L)
        if (wallTimeMillis != null) builder.put("wallTimeMillis", wallTimeMillis)
        return builder.build()
    }

    private suspend fun assertApproval(fixture: S317ScriptFixture, ticket: CapabilityTicket, state: RuntimeApprovalState) {
        val rows = fixture.approvals(ticket.address.task)
        val row = rows.single { it.id == ticket.address.id }
        assertEquals(ticket.operation, row.operation)
        assertEquals(ticket.binding, row.binding)
        assertEquals(
            "rows=${rows.map { it.id.value to it.state }} audit=${fixture.auditCodes(ticket.address.task)}",
            state,
            row.state,
        )
    }

    private suspend fun auditCodesFor(fixture: S317ScriptFixture, ticket: CapabilityTicket): List<String> =
        fixture.ledger.audit(ticket.address.task, com.deepstudent.services.runtime.api.TaskCursor.ZERO, 50)
            .filter { it.id.value.startsWith(ticket.address.id.value) }
            .map { it.code.value }

    private suspend fun awaitAcknowledged(fixture: S317ScriptFixture) = withTimeout(5_000) {
        while (fixture.store.pending(com.deepstudent.services.runtime.api.BusinessCompletionConsumers.RUNTIME, 10).isNotEmpty()) delay(10)
    }

    private suspend fun pollReceipt(
        fixture: S317ScriptFixture,
        task: com.deepstudent.services.runtime.api.RuntimeTaskGeneration,
    ): ScriptReceipt = withTimeout(5_000) {
        var receipt = fixture.store.findReceipt(fixture.taskId, task.generation)
        while (receipt == null) {
            delay(10)
            receipt = fixture.store.findReceipt(fixture.taskId, task.generation)
        }
        receipt
    }

    private fun addArgs(left: Long, right: Long): JsonValue = JsonValue.obj("a" to JsonValue.integer(left), "b" to JsonValue.integer(right))

    private class TwoAddsEngine : ScriptEngine {
        override fun execute(request: ScriptExecutionRequest): ScriptExecutionResult {
            val first = request.tools.call("builtin-script_add", addArgs(-2, 5)) as ScriptToolResult.Success
            val second = request.tools.call("builtin-script_add", addArgs(8, 3)) as ScriptToolResult.Success
            val firstSum = (first.value as JsonValue.Object)["sum"]!!
            val secondSum = (second.value as JsonValue.Object)["sum"]!!
            return ScriptExecutionResult.Success(
                JsonValue.obj("sums" to JsonValue.array(listOf(firstSum, secondSum))),
                ScriptExecutionStats(durationMillis = 1),
            )
        }

        private fun addArgs(left: Long, right: Long): JsonValue =
            JsonValue.obj("a" to JsonValue.integer(left), "b" to JsonValue.integer(right))
    }

    private class SingleAddEngine : ScriptEngine {
        override fun execute(request: ScriptExecutionRequest): ScriptExecutionResult =
            when (val result = request.tools.call("builtin-script_add", addArgs(-2, 5))) {
                is ScriptToolResult.Success -> ScriptExecutionResult.Success(result.value, ScriptExecutionStats(durationMillis = 1))

                is ScriptToolResult.Failure -> ScriptExecutionResult.Success(
                    JsonValue.obj("ok" to JsonValue.bool(false), "code" to JsonValue.text(result.code)),
                    ScriptExecutionStats(durationMillis = 1),
                )

                is ScriptToolResult.Fatal -> ScriptExecutionResult.Failure(
                    result.kind,
                    result.message,
                    ScriptExecutionStats(durationMillis = 1),
                )
            }

        private fun addArgs(left: Long, right: Long): JsonValue =
            JsonValue.obj("a" to JsonValue.integer(left), "b" to JsonValue.integer(right))
    }

    private class WallTimeEngine : ScriptEngine {
        val wallTimeReceived = CompletableDeferred<Unit>()

        override fun execute(request: ScriptExecutionRequest): ScriptExecutionResult {
            val result = request.tools.call(
                "builtin-script_add",
                JsonValue.obj("a" to JsonValue.integer(-2), "b" to JsonValue.integer(5)),
            )
            if (result is ScriptToolResult.Fatal && result.kind == ScriptFailureKind.WALL_TIME) {
                wallTimeReceived.complete(Unit)
                return ScriptExecutionResult.Failure(
                    ScriptFailureKind.WALL_TIME,
                    "wall time",
                    ScriptExecutionStats(durationMillis = 1_000),
                )
            }
            return ScriptExecutionResult.Failure(ScriptFailureKind.INTERNAL, "unexpected tool result", ScriptExecutionStats())
        }
    }
}
