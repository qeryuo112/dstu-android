package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.runtime.ProviderReplayCapture
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.application.tools.ToolLoopFailure
import com.deepstudent.features.chat.backend.application.tools.ToolLoopOutcome
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeRecordKey
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class S318ProviderToolLoopTest {
    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", targetContext.packageName)
    }

    private fun tempRoot() = Files.createTempDirectory(targetContext.cacheDir.toPath(), "s318-http-").toFile()

    @Test fun twoLoopedHttpRequestsUseApprovedAddAndFrozenTools(): Unit = runBlocking {
        val first = ProviderReplayPeer(ProviderReplayReply.sse(S318LoopFrames.toolCalls()))
        val second = ProviderReplayPeer(ProviderReplayReply.sse(S318LoopFrames.stop()))
        val lab = S318LoopLab(listOf(first, second), tempRoot())
        try {
            val controller = lab.start()
            assertProviderRequest(lab.capture(0))

            val ticketA = lab.fixture.ticket()
            assertTicketTarget(lab, ticketA, RuntimeState.WAITING_APPROVAL)
            assertFingerprint(ticketA)
            assertEquals("no handler runs before the first ticket", 0, lab.calls.get())
            assertEquals("the loop stays on the first HTTP exchange", 1, lab.transport.attempts)

            assertTrue(lab.fixture.broker.decide(ticketA.address, true))
            val ticketB = lab.fixture.ticket()
            assertTicketTarget(lab, ticketB, RuntimeState.WAITING_APPROVAL)
            assertFingerprint(ticketB)
            assertEquals("only the approved ticket runs", 1, lab.calls.get())
            assertEquals(1, lab.transport.attempts)
            assertNotEquals(ticketA.address.id, ticketB.address.id)
            assertNotEquals("each approved call has its own fingerprint", ticketA.binding.fingerprint, ticketB.binding.fingerprint)
            assertEquals(ticketA.address.task.generation, ticketB.address.task.generation)
            assertFalse("the settled A ticket cannot decide while B is still waiting", lab.fixture.broker.decide(ticketA.address, true))
            assertEquals("B still occupies the live approval queue", ticketB.address, lab.fixture.ticket().address)

            assertTrue(lab.fixture.broker.decide(ticketB.address, true))
            val secondRequest = lab.capture(1)
            val outcome = lab.awaitOutcome().getOrThrow()
            assertTrue(outcome is ToolLoopOutcome.Completed)
            assertEquals("done", (outcome as ToolLoopOutcome.Completed).finalRound.text)
            assertSecondRequest(secondRequest)

            val terminal = lab.fixture.terminal(controller)
            assertEquals(RuntimeState.COMPLETED, terminal.state)
            assertNull("the runtime owner is released", terminal.ownership.ownerId)
            assertEquals(ticketA.address.task.generation, terminal.ownership.generation)
            assertEquals(2, lab.transport.attempts)
            assertEquals(2, lab.calls.get())
            lab.fixture.ticketCleared()
            assertFalse("a settled ticket never decides after the terminal state", lab.fixture.broker.decide(ticketA.address, true))
            assertFalse(
                "the second settled ticket never decides after the terminal state",
                lab.fixture.broker.decide(ticketB.address, true),
            )
            assertApprovalRows(
                lab,
                terminal.ownership.generation,
                mapOf(
                    ticketA.address.id to (ticketA to RuntimeApprovalState.APPROVED),
                    ticketB.address.id to (ticketB to RuntimeApprovalState.APPROVED),
                ),
            )
            assertEquals(
                listOf(
                    ticketA.operation.value,
                    "APPROVED",
                    "authorized",
                    "returned",
                    ticketB.operation.value,
                    "APPROVED",
                    "authorized",
                    "returned",
                ),
                lab.fixture.auditCodes(terminal.ownership.generation.taskGeneration(lab.fixture.taskId)),
            )
            assertEquals("no artifact store for small results", 0, lab.artifacts.stores.get())
            assertEquals("no credential is read", 0, lab.credentialReads())
            assertSafeLogs(lab.logger)
        } finally {
            lab.close()
        }
    }

    @Test fun lengthAndEofNeverApproveOrExecute(): Unit = runBlocking {
        val lengthPeer = ProviderReplayPeer(ProviderReplayReply.sse(S318LoopFrames.length()))
        val lengthLab = S318LoopLab(listOf(lengthPeer), tempRoot())
        try {
            val controller = lengthLab.start()
            lengthLab.capture(0)
            val value = lengthLab.awaitOutcome().getOrThrow()
            assertTrue(value is ToolLoopOutcome.Failed)
            assertEquals(ToolLoopFailure.MODEL_INCOMPLETE, (value as ToolLoopOutcome.Failed).reason)
            val terminal = lengthLab.fixture.terminal(controller)
            assertCleanTerminalGate(lengthLab, terminal, expectedAttempts = 1)
        } finally {
            lengthLab.close()
        }

        val eofPeer = ProviderReplayPeer(ProviderReplayReply.sse(S318LoopFrames.truncatedEof()))
        val eofLab = S318LoopLab(listOf(eofPeer), tempRoot())
        try {
            val controller = eofLab.start()
            eofLab.capture(0)
            val value = eofLab.awaitOutcome().getOrThrow()
            assertTrue(value is ToolLoopOutcome.Failed)
            val failed = value as ToolLoopOutcome.Failed
            assertEquals(ToolLoopFailure.PROVIDER_FAILURE, failed.reason)
            assertEquals(ProviderFailureCode.STREAM_TRUNCATED, failed.providerCode)
            val terminal = eofLab.fixture.terminal(controller)
            assertCleanTerminalGate(eofLab, terminal, expectedAttempts = 1)
        } finally {
            eofLab.close()
        }
    }

    @Test fun parentCancellationDuringApprovalLeavesCancelledTicketAndNoTool(): Unit = runBlocking {
        val peer = ProviderReplayPeer(ProviderReplayReply.sse(S318LoopFrames.toolCalls()))
        val lab = S318LoopLab(listOf(peer), tempRoot())
        try {
            val controller = lab.start()
            lab.capture(0)
            val ticket = lab.fixture.ticket()
            assertTicketTarget(lab, ticket, RuntimeState.WAITING_APPROVAL)

            assertEquals(
                RuntimeCancelResult.Requested(lab.fixture.taskId),
                controller.cancelIfGeneration(lab.fixture.taskId, ticket.address.task.generation),
            )
            val thrown = lab.awaitOutcome().exceptionOrNull()
            assertTrue("the handler observes cancellation", thrown is CancellationException)

            val terminal = lab.fixture.terminal(controller)
            assertEquals(RuntimeState.CANCELLED, terminal.state)
            assertNull(terminal.ownership.ownerId)
            assertEquals(ticket.address.task.generation, terminal.ownership.generation)
            lab.fixture.ticketCleared()
            assertFalse(lab.fixture.broker.decide(ticket.address, true))
            assertApprovalRows(lab, terminal.ownership.generation, mapOf(ticket.address.id to (ticket to RuntimeApprovalState.CANCELLED)))
            assertEquals(
                listOf(ticket.operation.value, "CANCELLED", "cancelled"),
                lab.fixture.auditCodes(terminal.ownership.generation.taskGeneration(lab.fixture.taskId)),
            )
            assertEquals("the cancelled turn executed no tool", 0, lab.calls.get())
            assertEquals("only the first request was attempted", 1, lab.transport.attempts)
            assertEquals("nothing was stored", 0, lab.artifacts.stores.get())
            assertEquals("no credential was read", 0, lab.credentialReads())
        } finally {
            lab.close()
        }
    }

    @Test fun networkRewriteKeepsCollectorIdentityError(): Unit = runBlocking {
        val peer = ProviderReplayPeer(ProviderReplayReply.sse(S318LoopFrames.conflictingIdentity()))
        val lab = S318LoopLab(listOf(peer), tempRoot())
        try {
            val controller = lab.start()
            assertProviderRequest(lab.capture(0))
            val value = lab.awaitOutcome().getOrThrow()
            assertTrue(value is ToolLoopOutcome.Failed)
            val failed = value as ToolLoopOutcome.Failed
            assertEquals(ToolLoopFailure.TOOL_IDENTITY_CONFLICT, failed.reason)
            assertNull("the provider NETWORK rewrite is not the reported outcome", failed.providerCode)

            val terminal = lab.fixture.terminal(controller)
            assertEquals(RuntimeState.COMPLETED, terminal.state)
            assertNull(terminal.ownership.ownerId)
            assertEquals(1, lab.transport.attempts)
            assertEquals(0, lab.calls.get())
            assertEquals(0, lab.artifacts.stores.get())
            lab.fixture.ticketCleared()
            assertApprovalRows(lab, terminal.ownership.generation, emptyMap())
            assertEquals(
                emptyList<String>(),
                lab.fixture.auditCodes(terminal.ownership.generation.taskGeneration(lab.fixture.taskId)),
            )
            assertTrue(
                "the real adapter still logged its own NETWORK failure",
                lab.logger.records.any { record ->
                    record.event == "providers.openai_chat.failed" &&
                        record.fields["code"] == JsonValue.text("NETWORK")
                },
            )
        } finally {
            lab.close()
        }
    }

    private fun assertProviderRequest(capture: ProviderReplayCapture) {
        assertFalse("no bearer credential rides the request", capture.headers.containsKey("authorization"))
        assertFalse("no api-key credential rides the request", capture.headers.containsKey("x-api-key"))
        assertEquals("/v1/chat/completions", capture.path)
        assertEquals("POST", capture.method)
        val body = JsonValue.parseObject(capture.body)
        assertEquals(true, (body["stream"] as JsonValue.Bool).value)
        assertEquals("gpt-4o-mini", (body["model"] as JsonValue.Text).value)
        assertEquals("echo is not a callable object schema", expectedAdvertisedTools(), body["tools"])
    }

    private fun assertSecondRequest(capture: ProviderReplayCapture) {
        assertProviderRequest(capture)
        val body = JsonValue.parseObject(capture.body)
        assertParameters(body)
        val messages = body["messages"] as JsonValue.Array
        assertEquals(4, messages.values.size)
        val user = messages.values[0] as JsonValue.Object
        assertEquals("user", user.text("role"))
        assertEquals("question", user.text("content"))
        val assistant = messages.values[1] as JsonValue.Object
        assertEquals("assistant", assistant.text("role"))
        assertEquals("adding", assistant.text("content"))
        val calls = assistant["tool_calls"] as JsonValue.Array
        assertEquals(listOf("call-A", "call-B"), calls.values.map { (it as JsonValue.Object).text("id") })
        assertEquals(
            listOf("{\"a\":-2,\"b\":5}", "{\"a\":7,\"b\":4}"),
            calls.values.map { ((it as JsonValue.Object)["function"] as JsonValue.Object).text("arguments") },
        )
        calls.values.forEach { call ->
            val function = (call as JsonValue.Object)["function"] as JsonValue.Object
            assertEquals("function", call.text("type"))
            assertEquals("builtin-script_add", function.text("name"))
        }
        assertToolMessage(messages.values[2], "call-A", """{"sum":3}""")
        assertToolMessage(messages.values[3], "call-B", """{"sum":11}""")
    }

    private fun assertParameters(body: JsonValue.Object) {
        val tools = body["tools"] as JsonValue.Array
        val parameters = (((tools.values.single() as JsonValue.Object)["function"] as JsonValue.Object)["parameters"]) as JsonValue.Object
        assertEquals(
            JsonValue.array(listOf(JsonValue.text("a"), JsonValue.text("b"))),
            parameters["required"],
        )
        val properties = parameters["properties"] as JsonValue.Object
        assertEquals(JsonValue.Number.raw(Long.MIN_VALUE.toString()), (properties["a"] as JsonValue.Object)["minimum"])
        assertEquals(JsonValue.Number.raw(Long.MAX_VALUE.toString()), (properties["a"] as JsonValue.Object)["maximum"])
        assertEquals(JsonValue.Number.raw(Long.MIN_VALUE.toString()), (properties["b"] as JsonValue.Object)["minimum"])
        assertEquals(JsonValue.Number.raw(Long.MAX_VALUE.toString()), (properties["b"] as JsonValue.Object)["maximum"])
    }

    private fun assertToolMessage(message: JsonValue, id: String, content: String) {
        val tool = message as JsonValue.Object
        assertEquals("tool", tool.text("role"))
        assertEquals("builtin-script_add", tool.text("name"))
        assertEquals(id, tool.text("tool_call_id"))
        assertEquals(content, tool.text("content"))
    }

    private fun assertFingerprint(ticket: CapabilityTicket) {
        assertTrue("ticket fingerprint is a full sha256", Regex("[0-9a-f]{64}").matches(ticket.binding.fingerprint))
    }

    private suspend fun assertTicketTarget(lab: S318LoopLab, ticket: CapabilityTicket, state: RuntimeState) {
        val snapshot = lab.fixture.ledger.snapshot(lab.fixture.taskId)
        assertNotNull(snapshot)
        assertEquals(state, snapshot!!.state)
        assertEquals(lab.fixture.taskId, ticket.address.task.taskId)
        assertEquals(snapshot.ownership.generation, ticket.address.task.generation)
        assertEquals("the ticket is bound to the instrumented App UID", Process.myUid(), ticket.binding.uid)
    }

    private suspend fun assertApprovalRows(
        lab: S318LoopLab,
        generation: Long,
        expected: Map<RuntimeRecordKey, Pair<CapabilityTicket, RuntimeApprovalState>>,
    ) {
        val rows = lab.fixture.ledger.approvals(RuntimeTaskGeneration(lab.fixture.taskId, generation), null, 10)
        assertEquals(expected.keys, rows.map { it.id }.toSet())
        assertEquals("exactly the expected persisted tickets", expected.size, rows.size)
        rows.forEach { row ->
            val (ticket, state) = expected.getValue(row.id)
            assertEquals("the persisted operation equals the ticket's", ticket.operation, row.operation)
            assertEquals("the persisted binding equals the ticket's", ticket.binding, checkNotNull(row.binding))
            assertEquals(state, row.state)
            assertTrue(Regex("tools\\.(invoke|external_reapproval)\\.[0-9a-f]{64}").matches(row.operation.value))
            assertTrue(Regex("[0-9a-f]{64}").matches(ticket.binding.fingerprint))
        }
    }

    private suspend fun assertCleanTerminalGate(lab: S318LoopLab, terminal: RuntimeSnapshot, expectedAttempts: Int) {
        assertEquals(RuntimeState.COMPLETED, terminal.state)
        assertNull(terminal.ownership.ownerId)
        val generation = terminal.ownership.generation
        lab.fixture.ticketCleared()
        assertApprovalRows(lab, generation, emptyMap())
        assertEquals(emptyList<String>(), lab.fixture.auditCodes(RuntimeTaskGeneration(lab.fixture.taskId, generation)))
        assertEquals("no handler ran", 0, lab.calls.get())
        assertEquals("exactly one HTTP attempt", expectedAttempts, lab.transport.attempts)
        assertEquals("nothing was stored", 0, lab.artifacts.stores.get())
        assertEquals("no credential was read", 0, lab.credentialReads())
    }

    private fun assertSafeLogs(logger: S318RecordingLogger) {
        logger.records.forEach { record ->
            val rendered = record.event + " " + record.fields.canonical()
            assertFalse("tool name leaked into logs", rendered.contains("builtin-script"))
            assertFalse("tool call id leaked into logs", rendered.contains("call-A") || rendered.contains("call-B"))
            assertFalse("user text leaked into logs", rendered.contains("question"))
        }
    }

    private fun JsonValue.Object.text(key: String): String = ((get(key) as? JsonValue.Text)?.value).orEmpty()
}

private fun Long.taskGeneration(taskId: com.deepstudent.core.common.id.TaskId): RuntimeTaskGeneration = RuntimeTaskGeneration(taskId, this)
