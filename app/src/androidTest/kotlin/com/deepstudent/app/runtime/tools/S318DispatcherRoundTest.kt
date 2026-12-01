package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.application.tools.ToolLoop
import com.deepstudent.features.chat.backend.application.tools.ToolLoopLimits
import com.deepstudent.features.chat.backend.application.tools.ToolLoopModel
import com.deepstudent.features.chat.backend.application.tools.ToolLoopOutcome
import com.deepstudent.features.chat.backend.application.tools.ToolLoopTurn
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamResult
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolApproval
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolExecutionGate
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.api.ToolTurnState
import com.deepstudent.services.tools.backend.ToolDispatcher
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test-only gate around the real dispatcher. It is not an approval bridge: it only refuses any
 * caller/descriptor/binding outside the fixed synthetic round and otherwise runs the callback.
 */
private class S318RoundTestGate : ToolExecutionGate {
    override val parallelSafe: Boolean = true

    override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult {
        check(approval.caller == ToolCaller(ToolOrigin.CHAT, "principal-round")) { "unexpected caller" }
        check(approval.descriptor.owner == "fixture-round") { "unexpected descriptor owner" }
        check(approval.descriptor.name in setOf(S318DispatcherRoundTest.READ, S318DispatcherRoundTest.WRITE)) { "unexpected descriptor" }
        check(approval.binding.target == ToolTarget.APP && approval.binding.uid == Process.myUid()) { "unexpected target" }
        check(approval.binding.resourceKey == S318DispatcherRoundTest.RESOURCE) { "unexpected resource key" }
        return run()
    }
}

@RunWith(AndroidJUnit4::class)
class S318DispatcherRoundTest {
    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
    }

    @Test fun readWindowWriteTurnAndLaterReadShareTheTrustedResource(): Unit = runTest {
        val aEntered = CompletableDeferred<Unit>()
        val aRelease = CompletableDeferred<Unit>()
        val bDone = CompletableDeferred<Unit>()
        val writeEntered = CompletableDeferred<Unit>()
        val writeRelease = CompletableDeferred<Unit>()
        val readA = AtomicInteger()
        val readB = AtomicInteger()
        val readNew = AtomicInteger()
        val writes = AtomicInteger()

        val readHandler = ToolHandler { arguments ->
            when (number(arguments, "a")) {
                1L -> {
                    readA.incrementAndGet()
                    aEntered.complete(Unit)
                    aRelease.await()
                    sum(3)
                }

                5L -> {
                    aEntered.await()
                    readB.incrementAndGet()
                    bDone.complete(Unit)
                    sum(11)
                }

                else -> {
                    readNew.incrementAndGet()
                    sum(number(arguments, "a") + 1)
                }
            }
        }
        val writeHandler = ToolHandler { _ ->
            writes.incrementAndGet()
            writeEntered.complete(Unit)
            writeRelease.await()
            ToolHandlerResult.Success(JsonValue.obj("written" to JsonValue.integer(1)))
        }
        val registry = ToolRegistry().apply {
            register(descriptor(READ, ToolAccess.READ), readHandler)
            register(descriptor(WRITE, ToolAccess.WRITE), writeHandler)
        }
        val real = ToolDispatcher(registry, ToolBindingResolver { _, _, _ -> binding() })
        val recording = RecordingRoundDispatch(real)
        val loop = ToolLoop(recording, S318RejectingArtifacts())
        val gate = S318RoundTestGate()
        val seed = listOf(ProviderMessage(ProviderRole.USER, "question"))

        val readModel = RecordingModel(
            listOf(
                toolRound(
                    "plan",
                    ToolCall(0, "call-A", READ, """{"a":1,"b":2}"""),
                    ToolCall(1, "call-B", READ, """{"a":5,"b":6}"""),
                ),
                stopRound("read-done"),
            ),
        )
        val readRun = async { loop.run(turn("msg-read", gate), readModel, seed) }
        runCurrent()
        assertTrue("A entered the shared stripe", aEntered.isCompleted)
        assertTrue("B completed while A was still blocked", bDone.isCompleted)
        assertFalse("A has not been released yet", aRelease.isCompleted)
        assertEquals(1, readA.get())
        assertEquals(1, readB.get())

        val writePrepared = recording.expect("call-W")
        val writeModel = RecordingModel(
            listOf(
                toolRound(
                    "write",
                    ToolCall(0, "call-W", WRITE, """{"a":9,"b":0,"resource_key":"model-claims-other"}"""),
                ),
                stopRound("write-done"),
            ),
        )
        val writeRun = async { loop.run(turn("msg-write", gate), writeModel, seed) }
        runCurrent()
        assertTrue("the write prepared the actual call before contending for locks", writePrepared.isCompleted)
        val writeRecord = writePrepared.await()
        assertEquals(ToolAccess.WRITE, writeRecord.access)
        assertEquals("the host resolver owns the resource key", S318DispatcherRoundTest.RESOURCE, writeRecord.resourceKey)
        assertFalse("the write never entered while A holds the read permit", writeEntered.isCompleted)
        assertEquals(0, writes.get())
        val readRecords = recording.records.filter { it.callId == "call-A" || it.callId == "call-B" }
        assertEquals(setOf("call-A", "call-B"), readRecords.map { it.callId }.toSet())
        readRecords.forEach { record ->
            assertEquals(ToolAccess.READ, record.access)
            assertEquals(S318DispatcherRoundTest.RESOURCE, record.resourceKey)
        }

        aRelease.complete(Unit)
        runCurrent()
        assertTrue("the writer entered after the read permits were released", writeEntered.isCompleted)
        assertEquals(1, writes.get())

        val read3Prepared = recording.expect("call-C")
        val read3Model = RecordingModel(listOf(toolRound("later", ToolCall(0, "call-C", READ, """{"a":11,"b":12}"""))))
        val read3 = async { loop.run(turn("msg-read-3", gate), read3Model, seed) }
        runCurrent()
        assertTrue("the later read prepared the actual call", read3Prepared.isCompleted)
        val read3Record = read3Prepared.await()
        assertEquals(ToolAccess.READ, read3Record.access)
        assertEquals(S318DispatcherRoundTest.RESOURCE, read3Record.resourceKey)
        assertEquals("the later read cannot enter while the writer holds the stripe", 0, readNew.get())

        read3.cancelAndJoin()
        assertEquals("the cancelled read never continued the loop", 1, read3Model.requests.size)
        assertEquals("the cancelled read never executed", 0, readNew.get())
        assertTrue(runCatching { read3.await() }.exceptionOrNull() is CancellationException)

        writeRelease.complete(Unit)
        runCurrent()
        val writeOutcome = writeRun.await()
        assertEquals("write-done", (writeOutcome as ToolLoopOutcome.Completed).finalRound.text)
        assertEquals(2, writeModel.requests.size)
        assertEquals(3, writeModel.requests[1].size)
        val writeHistoryCalls = JsonValue.parse(checkNotNull(writeModel.requests[1][1].toolCallsJson)) as JsonValue.Array
        assertEquals(
            listOf("call-W"),
            writeHistoryCalls.values.map { ((it as JsonValue.Object)["id"] as JsonValue.Text).value },
        )
        assertEquals("""{"written":1}""", writeModel.requests[1][2].text)

        val read4Model = RecordingModel(
            listOf(
                toolRound("final", ToolCall(0, "call-D", READ, """{"a":13,"b":14}""")),
                stopRound("final-read"),
            ),
        )
        val read4 = loop.run(turn("msg-read-4", gate), read4Model, seed)
        runCurrent()
        assertEquals("final-read", (read4 as ToolLoopOutcome.Completed).finalRound.text)
        assertEquals("a later read completes after the writer released the stripe", 1, readNew.get())
        assertEquals(1, writes.get())

        val readOutcome = readRun.await()
        assertEquals("read-done", (readOutcome as ToolLoopOutcome.Completed).finalRound.text)
        assertEquals(2, readModel.requests.size)
        val secondHistory = readModel.requests[1]
        assertEquals(4, secondHistory.size)
        val calls = JsonValue.parse(checkNotNull(secondHistory[1].toolCallsJson)) as JsonValue.Array
        assertEquals(
            listOf("call-A", "call-B"),
            calls.values.map { ((it as JsonValue.Object)["id"] as JsonValue.Text).value },
        )
        assertEquals("""{"sum":3}""", secondHistory[2].text)
        assertEquals("call-A", secondHistory[2].toolCallId)
        assertEquals("""{"sum":11}""", secondHistory[3].text)
        assertEquals("call-B", secondHistory[3].toolCallId)
    }

    @Test fun parentCancellationJoinsEveryStartedParallelReadWithoutContinuing(): Unit = runTest {
        val aEntered = CompletableDeferred<Unit>()
        val bEntered = CompletableDeferred<Unit>()
        val cEntered = CompletableDeferred<Unit>()
        val bUnwinding = CompletableDeferred<Unit>()
        val bMayFinish = CompletableDeferred<Unit>()
        val aFinally = AtomicInteger()
        val bFinally = AtomicInteger()
        val readHandler = ToolHandler { arguments ->
            when (number(arguments, "a")) {
                1L -> try {
                    aEntered.complete(Unit)
                    awaitCancellation()
                } finally {
                    aFinally.incrementAndGet()
                }

                5L -> try {
                    bEntered.complete(Unit)
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        bUnwinding.complete(Unit)
                        bMayFinish.await()
                        bFinally.incrementAndGet()
                    }
                }

                11L -> {
                    cEntered.complete(Unit)
                    sum(23)
                }

                13L -> sum(27)

                else -> error("unexpected read arguments")
            }
        }
        val registry = ToolRegistry().apply { register(descriptor(READ, ToolAccess.READ), readHandler) }
        val real = ToolDispatcher(registry, ToolBindingResolver { _, _, _ -> binding() })
        val recording = RecordingRoundDispatch(real)
        val artifacts = S318RejectingArtifacts()
        val loop = ToolLoop(recording, artifacts, ToolLoopLimits(parallelism = 2))
        val gate = S318RoundTestGate()
        val seed = listOf(ProviderMessage(ProviderRole.USER, "question"))
        val model = RecordingModel(
            listOf(
                toolRound(
                    "cancel",
                    ToolCall(0, "call-A", READ, """{"a":1,"b":2}"""),
                    ToolCall(1, "call-B", READ, """{"a":5,"b":6}"""),
                    ToolCall(2, "call-C", READ, """{"a":11,"b":12}"""),
                ),
            ),
        )
        val parent = async { loop.run(turn("msg-cancel-reads", gate), model, seed) }
        try {
            withTimeout(5_000) {
                aEntered.await()
                bEntered.await()
            }
            runCurrent()
            assertEquals(
                "all three reads were prepared on the trusted resource",
                listOf("call-A", "call-B", "call-C").map { RecordingRoundDispatch.Record(it, ToolAccess.READ, RESOURCE) },
                recording.records.toList(),
            )
            assertTrue("the parent is still running", parent.isActive)
            assertEquals("A is still suspended", 0, aFinally.get())
            assertFalse("B is still suspended", bUnwinding.isCompleted)
            assertFalse("the third read is outside the active window", cEntered.isCompleted)

            parent.cancel()
            withTimeout(5_000) { bUnwinding.await() }
            runCurrent()
            assertEquals("A unwound after cancellation", 1, aFinally.get())
            assertFalse("the parent must still wait for B's finally", parent.isCompleted)
        } finally {
            bMayFinish.complete(Unit)
        }
        withTimeout(5_000) { parent.join() }
        assertTrue(runCatching { parent.await() }.exceptionOrNull() is CancellationException)
        assertEquals("A ran its finally exactly once", 1, aFinally.get())
        assertEquals("B ran its finally exactly once", 1, bFinally.get())
        assertFalse("the third read never entered", cEntered.isCompleted)
        assertEquals("only the initial user history reached the model; no TOOL messages", listOf(seed), model.requests.toList())
        assertEquals("nothing was stored for the cancelled turn", 0, artifacts.stores.get())

        val laterModel = RecordingModel(
            listOf(
                toolRound("later", ToolCall(0, "call-D", READ, """{"a":13,"b":14}""")),
                stopRound("after-cancel"),
            ),
        )
        val later = withTimeout(5_000) { loop.run(turn("msg-after-cancel-reads", gate), laterModel, seed) }
        assertEquals("after-cancel", (later as ToolLoopOutcome.Completed).finalRound.text)
        assertEquals(RecordingRoundDispatch.Record("call-D", ToolAccess.READ, RESOURCE), recording.records.last())
        assertEquals(
            ProviderMessage(ProviderRole.TOOL, """{"sum":27}""", name = READ, toolCallId = "call-D"),
            laterModel.requests[1].last(),
        )
    }

    // ------------------------------------------------------------------ helpers

    private fun turn(messageId: String, gate: ToolExecutionGate) = ToolLoopTurn(
        session = ToolSession(ToolCaller(ToolOrigin.CHAT, "principal-round"), gate, ToolTurnState()),
        messageId = messageId,
        generation = 1,
        advertisedNames = setOf(READ, WRITE),
    )

    private fun descriptor(name: String, access: ToolAccess) = ToolDescriptor(
        name = name,
        owner = "fixture-round",
        version = 1,
        description = "synthetic round tool",
        input = ToolSchema.signedIntegerPair("a", "b"),
        policy = ToolPolicy(
            capability = "test.round",
            targets = setOf(ToolTarget.APP),
            access = access,
            sensitivity = ToolSensitivity.LOW,
            provenance = ToolProvenance.LOCAL,
        ),
    )

    private fun binding() = ToolBinding(ToolTarget.APP, Process.myUid(), RESOURCE, 8_000, 65_536)

    private fun number(arguments: JsonValue, key: String): Long =
        ((arguments as JsonValue.Object)[key] as JsonValue.Number).asLongOrNull() ?: error("missing $key")

    private fun sum(value: Long) = ToolHandlerResult.Success(JsonValue.obj("sum" to JsonValue.integer(value)))

    private data class ToolCall(val index: Int, val id: String, val name: String, val arguments: String)

    private fun toolRound(text: String, vararg calls: ToolCall) = RecordingModel.Round(
        emit = { sink ->
            sink.emit(ProviderStreamEvent.TextDelta(text))
            calls.forEach { call ->
                sink.emit(
                    ProviderStreamEvent.ToolCallDelta(
                        call.index,
                        call.id,
                        "function",
                        call.name,
                        call.arguments,
                        argumentsComplete = true,
                    ),
                )
            }
            sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
        },
        result = ProviderStreamResult(text, stopReason = ProviderStopReason.TOOL_CALL),
    )

    private fun stopRound(text: String) = RecordingModel.Round(
        emit = { sink ->
            sink.emit(ProviderStreamEvent.TextDelta(text))
            sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.STOP))
        },
        result = ProviderStreamResult(text, stopReason = ProviderStopReason.STOP),
    )

    companion object {
        const val READ = "fixture_round_read"
        const val WRITE = "fixture_round_write"
        const val RESOURCE = "fixture.shared"
    }
}

/** Records prepared access/resource key after the real dispatcher decided, without changing it. */
private class RecordingRoundDispatch(private val delegate: ToolDispatchPort) : ToolDispatchPort by delegate {
    data class Record(val callId: String, val access: ToolAccess, val resourceKey: String?)

    val records = CopyOnWriteArrayList<Record>()
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Record>>()

    fun expect(callId: String): CompletableDeferred<Record> = waiting.getOrPut(callId) { CompletableDeferred() }

    override fun prepare(session: ToolSession, invocation: ToolInvocation): ToolPreparation {
        val preparation = delegate.prepare(session, invocation)
        if (preparation is ToolPreparation.Ready) {
            val record = Record(invocation.callId, preparation.call.access, preparation.call.resourceKey)
            records += record
            waiting[invocation.callId]?.complete(record)
        }
        return preparation
    }
}

private class RecordingModel(private val rounds: List<Round>) : ToolLoopModel {
    class Round(val emit: suspend (ProviderEventSink) -> Unit, val result: ProviderStreamResult)

    val requests = CopyOnWriteArrayList<List<ProviderMessage>>()

    override suspend fun request(history: List<ProviderMessage>, events: ProviderEventSink): ProviderResult<ProviderStreamResult> {
        val index = requests.also { it += history }.size - 1
        check(index < rounds.size) { "model received more requests than scripted rounds" }
        val round = rounds[index]
        round.emit(events)
        return ProviderResult.Success(round.result)
    }
}
