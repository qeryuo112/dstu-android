package com.deepstudent.features.chat.backend.application.tools

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderNativeHistory
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamResult
import com.deepstudent.services.tools.api.PreparedToolCall
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolApproval
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolDispatchCodes
import com.deepstudent.services.tools.api.ToolDispatchPort
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolExecutionGate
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ToolLoopCoreTest {
    @Test fun orderedParallelToolRoundContinuesWithOriginalIds() = coreTest {
        val aStarted = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val bFinished = CompletableDeferred<Unit>()
        val dispatch = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
            executeBehavior = { prepared ->
                when (prepared.callId) {
                    "call-A" -> {
                        aStarted.complete(Unit)
                        releaseA.await()
                        ToolDispatchResult.Success(sumOutput(3), external = false)
                    }

                    "call-B" -> {
                        aStarted.await()
                        bFinished.complete(Unit)
                        ToolDispatchResult.Success(sumOutput(11), external = false)
                    }

                    else -> ToolDispatchResult.Failure(ToolDispatchCodes.TOOL_NOT_FOUND)
                }
            }
        }
        val native = ProviderNativeHistory(ProviderProtocol.OPENAI_CHAT_COMPLETIONS, "scope-test", "{\"state\":true}")
        val model = ScriptedModel(
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.TextDelta("plan"))
                sink.emit(ProviderStreamEvent.ReasoningDelta("think"))
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-A", "function", "test_add", "{\"a\":1"))
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, null, null, null, ",\"b\":2}"))
                sink.emit(
                    ProviderStreamEvent.ToolCallDelta(1, "call-B", "function", "test_add", "{\"a\":5,\"b\":6}", argumentsComplete = true),
                )
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("plan", stopReason = ProviderStopReason.TOOL_CALL, nativeHistory = native))
            },
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.TextDelta("done"))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.STOP))
                ProviderResult.Success(ProviderStreamResult("done", stopReason = ProviderStopReason.STOP))
            },
        )
        val loop = ToolLoop(dispatch, RecordingArtifacts())
        val outcome = async { loop.run(turn(), model, userHistory()) }
        assertTrue("A must start before B is released", runCatching { withTimeout(OBSERVE) { aStarted.await() } }.isSuccess)
        assertTrue("B must complete while A is still suspended", runCatching { withTimeout(OBSERVE) { bFinished.await() } }.isSuccess)
        assertEquals(setOf("call-A", "call-B"), dispatch.executed.toSet())
        releaseA.complete(Unit)
        val result = withTimeout(TEST) { outcome.await() }
        assertTrue(result is ToolLoopOutcome.Completed)
        result as ToolLoopOutcome.Completed
        assertEquals("done", result.finalRound.text)
        assertEquals(2, model.requests.size)
        assertEquals(userHistory(), model.requests[0])
        assertNotSame("each request gets its own history snapshot", model.requests[0], model.requests[1])
        val second = model.requests[1]
        assertEquals(4, second.size)
        assertEquals(ProviderRole.USER, second[0].role)
        assertEquals("question", second[0].text)
        val assistant = second[1]
        assertEquals(ProviderRole.ASSISTANT, assistant.role)
        assertEquals("plan", assistant.text)
        assertEquals("think", assistant.reasoningContent)
        assertEquals(native, assistant.nativeContent?.state)
        val calls = JsonValue.parse(checkNotNull(assistant.toolCallsJson)) as JsonValue.Array
        assertEquals(listOf("call-A", "call-B"), calls.values.map { (it as JsonValue.Object).text("id") })
        assertEquals(
            listOf("{\"a\":1,\"b\":2}", "{\"a\":5,\"b\":6}"),
            calls.values.map { ((it as JsonValue.Object)["function"] as JsonValue.Object).text("arguments") },
        )
        assertEquals(ProviderRole.TOOL, second[2].role)
        assertEquals("test_add", second[2].name)
        assertEquals("call-A", second[2].toolCallId)
        assertEquals("""{"sum":3}""", second[2].text)
        assertEquals("call-B", second[3].toolCallId)
        assertEquals("""{"sum":11}""", second[3].text)
    }

    @Test fun callAndRequestBudgetsNeverExecutePartially() = coreTest {
        val bothCalls = ScriptedModel(
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-A", "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                sink.emit(ProviderStreamEvent.ToolCallDelta(1, "call-B", "function", "test_add", "{\"a\":2}", argumentsComplete = true))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("ask", stopReason = ProviderStopReason.TOOL_CALL))
            },
        )
        val callLimited = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
        }
        val first = ToolLoop(callLimited, RecordingArtifacts(), ToolLoopLimits(maxCalls = 1)).run(turn(), bothCalls, userHistory())
        assertTrue(first is ToolLoopOutcome.Failed)
        assertEquals(ToolLoopFailure.TOOL_CALL_LIMIT, (first as ToolLoopOutcome.Failed).reason)
        assertEquals("no call is prepared when the batch exceeds the call budget", 0, callLimited.prepared.size)
        assertEquals(0, callLimited.executed.size)
        assertEquals(1, bothCalls.requests.size)

        val oneTool = ScriptedModel(
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-A", "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("ask", stopReason = ProviderStopReason.TOOL_CALL))
            },
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.TextDelta("never"))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.STOP))
                ProviderResult.Success(ProviderStreamResult("never", stopReason = ProviderStopReason.STOP))
            },
        )
        val requestLimited = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
        }
        val second = ToolLoop(
            requestLimited,
            RecordingArtifacts(),
            ToolLoopLimits(maxModelRequests = 1),
        ).run(turn(), oneTool, userHistory())
        assertTrue(second is ToolLoopOutcome.Failed)
        assertEquals(ToolLoopFailure.MODEL_REQUEST_LIMIT, (second as ToolLoopOutcome.Failed).reason)
        assertEquals(1, oneTool.requests.size)
        assertEquals(listOf("call-A"), requestLimited.executed)

        val duplicate = ScriptedModel(
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-A", "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("ask", stopReason = ProviderStopReason.TOOL_CALL))
            },
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-B", "function", "test_add", "{\"a\":2}", argumentsComplete = true))
                sink.emit(ProviderStreamEvent.ToolCallDelta(1, "call-A", "function", "test_add", "{\"a\":3}", argumentsComplete = true))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("again", stopReason = ProviderStopReason.TOOL_CALL))
            },
        )
        val duplicateDispatch = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
        }
        val third = ToolLoop(duplicateDispatch, RecordingArtifacts()).run(turn(), duplicate, userHistory())
        assertTrue(third is ToolLoopOutcome.Failed)
        assertEquals(ToolLoopFailure.DUPLICATE_CALL_ID, (third as ToolLoopOutcome.Failed).reason)
        assertEquals("the repeated id must not let the new batch run", listOf("call-A"), duplicateDispatch.prepared)
        assertEquals(listOf("call-A"), duplicateDispatch.executed)
        assertEquals(2, duplicate.requests.size)
    }

    @Test fun incompleteStreamKeepsToolsUnexecuted() = coreTest {
        val model = ScriptedModel(
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-A", "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.LENGTH))
                ProviderResult.Success(ProviderStreamResult("cut", stopReason = ProviderStopReason.LENGTH))
            },
        )
        val dispatch = TestDispatch()
        val outcome = ToolLoop(dispatch, RecordingArtifacts()).run(turn(), model, userHistory())
        assertTrue(outcome is ToolLoopOutcome.Failed)
        assertEquals(ToolLoopFailure.MODEL_INCOMPLETE, (outcome as ToolLoopOutcome.Failed).reason)
        assertEquals(0, dispatch.prepared.size)
        assertEquals(0, dispatch.executed.size)
        assertEquals(1, model.requests.size)
    }

    @Test fun collectorIdentityConflictSurvivesProviderNetworkRewrite() = coreTest {
        val model = ScriptedModel(
            Script { _, sink ->
                try {
                    sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-A", "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                    sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-B", "function", "test_add", "{\"a\":2}", argumentsComplete = true))
                    ProviderResult.Success(ProviderStreamResult("x", stopReason = ProviderStopReason.TOOL_CALL))
                } catch (failure: ToolModelRoundException) {
                    ProviderResult.Failure(ProviderFailure(ProviderFailureCode.NETWORK))
                }
            },
        )
        val dispatch = TestDispatch()
        val outcome = ToolLoop(dispatch, RecordingArtifacts()).run(turn(), model, userHistory())
        assertTrue(outcome is ToolLoopOutcome.Failed)
        val failed = outcome as ToolLoopOutcome.Failed
        assertEquals(ToolLoopFailure.TOOL_IDENTITY_CONFLICT, failed.reason)
        assertEquals("the provider code is dropped in favour of the collector error", null, failed.providerCode)
        assertEquals(0, dispatch.prepared.size)
        assertEquals(0, dispatch.executed.size)
        assertEquals(1, model.requests.size)
    }

    @Test fun invalidAndUnadvertisedSlotsFailInPlaceWhileValidCallRuns() = coreTest {
        val model = ScriptedModel(
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-X", "function", "test_add", "{"))
                sink.emit(ProviderStreamEvent.ToolCallDelta(1, "call-Y", "function", "other_tool", "{\"a\":1}", argumentsComplete = true))
                sink.emit(
                    ProviderStreamEvent.ToolCallDelta(2, "call-Z", "function", "test_add", "{\"a\":7,\"b\":2}", argumentsComplete = true),
                )
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("mixed", stopReason = ProviderStopReason.TOOL_CALL))
            },
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.TextDelta("done"))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.STOP))
                ProviderResult.Success(ProviderStreamResult("done", stopReason = ProviderStopReason.STOP))
            },
        )
        val dispatch = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
            executeBehavior = { ToolDispatchResult.Success(sumOutput(9), external = false) }
        }
        val result = ToolLoop(dispatch, RecordingArtifacts()).run(turn(), model, userHistory())
        assertTrue(result is ToolLoopOutcome.Completed)
        assertEquals(listOf("call-Z"), dispatch.prepared)
        assertEquals(listOf("call-Z"), dispatch.executed)
        val history = model.requests[1]
        assertEquals(5, history.size)
        assertEquals(ProviderRole.ASSISTANT, history[1].role)
        assertEquals("""{"error":"ARGUMENTS_INVALID"}""", history[2].text)
        assertEquals("call-X", history[2].toolCallId)
        assertEquals("test_add", history[2].name)
        assertEquals("""{"error":"TOOL_NOT_ADVERTISED"}""", history[3].text)
        assertEquals("call-Y", history[3].toolCallId)
        assertEquals("""{"sum":9}""", history[4].text)
        assertEquals("call-Z", history[4].toolCallId)
    }

    @Test fun providerFailuresKeepTheirCodeAndExplicitCancellationPropagates() = coreTest {
        val failing = ScriptedModel(
            Script { _, _ -> ProviderResult.Failure(ProviderFailure(ProviderFailureCode.RATE_LIMITED)) },
        )
        val outcome = ToolLoop(TestDispatch(), RecordingArtifacts()).run(turn(), failing, userHistory())
        assertTrue(outcome is ToolLoopOutcome.Failed)
        val failed = outcome as ToolLoopOutcome.Failed
        assertEquals(ToolLoopFailure.PROVIDER_FAILURE, failed.reason)
        assertEquals(ProviderFailureCode.RATE_LIMITED, failed.providerCode)

        val cancelled = ScriptedModel(
            Script { _, _ -> ProviderResult.Cancelled },
        )
        val thrown = runCatching { ToolLoop(TestDispatch(), RecordingArtifacts()).run(turn(), cancelled, userHistory()) }
        assertTrue("an explicit provider cancellation must surface as cancellation", thrown.exceptionOrNull() is CancellationException)
    }

    @Test fun parentCancellationJoinsStartedSiblingsAndRunsNothingElse() = coreTest {
        val aEntered = CompletableDeferred<Unit>()
        val bEntered = CompletableDeferred<Unit>()
        val aFinally = CompletableDeferred<Unit>()
        val bFinally = CompletableDeferred<Unit>()
        val cStarted = CompletableDeferred<Unit>()
        val artifacts = RecordingArtifacts()
        val dispatch = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
            executeBehavior = { prepared ->
                when (prepared.callId) {
                    "call-A" -> {
                        aEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            aFinally.complete(Unit)
                        }
                    }

                    "call-B" -> {
                        bEntered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            bFinally.complete(Unit)
                        }
                    }

                    else -> {
                        cStarted.complete(Unit)
                        ToolDispatchResult.Success(JsonValue.Object.EMPTY, external = false)
                    }
                }
            }
        }
        val model = ScriptedModel(
            Script { _, sink ->
                for ((index, id) in listOf("call-A", "call-B", "call-C").withIndex()) {
                    sink.emit(ProviderStreamEvent.ToolCallDelta(index, id, "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                }
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("wide", stopReason = ProviderStopReason.TOOL_CALL))
            },
        )
        val loop = ToolLoop(dispatch, artifacts, ToolLoopLimits(parallelism = 2))
        val outcome = async { loop.run(turn(), model, userHistory()) }
        assertTrue(runCatching { withTimeout(OBSERVE) { aEntered.await() } }.isSuccess)
        assertTrue(runCatching { withTimeout(OBSERVE) { bEntered.await() } }.isSuccess)
        outcome.cancelAndJoin()
        assertTrue("started siblings ran their finally", aFinally.isCompleted && bFinally.isCompleted)
        assertFalse("the third call never started", cStarted.isCompleted)
        assertEquals(1, model.requests.size)
        assertEquals("no artifact is stored for a cancelled turn", 0, artifacts.stored.size)
    }

    @Test fun oversizedResultsAreStoredOnceAndStorageFailuresStayInTheirSlot() = coreTest {
        val storedText = "OK" + "粤𠮷".repeat(600)
        val failedText = "FAIL" + "粤𠮷".repeat(600)
        val outputs = mapOf(
            "call-small" to JsonValue.obj("small" to JsonValue.integer(1)),
            "call-big-ok" to JsonValue.obj("text" to JsonValue.text(storedText)),
            "call-big-fail" to JsonValue.obj("text" to JsonValue.text(failedText)),
        )
        val model = ScriptedModel(
            Script { _, sink ->
                outputs.keys.forEachIndexed { index, id ->
                    sink.emit(ProviderStreamEvent.ToolCallDelta(index, id, "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                }
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("big", stopReason = ProviderStopReason.TOOL_CALL))
            },
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.TextDelta("done"))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.STOP))
                ProviderResult.Success(ProviderStreamResult("done", stopReason = ProviderStopReason.STOP))
            },
        )
        val artifacts = RecordingArtifacts().apply {
            failFor = { bytes -> String(bytes, Charsets.UTF_8).contains("FAIL") }
        }
        val dispatch = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
            executeBehavior = { prepared -> ToolDispatchResult.Success(checkNotNull(outputs[prepared.callId]), external = false) }
        }
        val result = ToolLoop(dispatch, artifacts, ToolLoopLimits(maxCalls = 3)).run(turn(), model, userHistory())
        assertTrue(result is ToolLoopOutcome.Completed)
        assertEquals("both oversized payloads reached the sink", 2, artifacts.stored.size)

        val history = model.requests[1]
        val storedBytes = JsonValue.obj("text" to JsonValue.text(storedText)).canonical().toByteArray(Charsets.UTF_8)
        val storedCanonical = String(storedBytes, Charsets.UTF_8)
        val reference = history[3].text
        val parsed = JsonValue.parseObject(reference)
        assertEquals(true, (parsed["truncated"] as JsonValue.Bool).value)
        assertEquals("att_test", (parsed["attachment_id"] as JsonValue.Text).value)
        assertEquals("res_test", (parsed["resource_id"] as JsonValue.Text).value)
        assertEquals(Digests.sha256Hex(storedBytes), (parsed["sha256"] as JsonValue.Text).value)
        assertEquals(storedBytes.size.toLong(), (parsed["bytes"] as JsonValue.Number).asLongOrNull())
        val preview = (parsed["preview"] as JsonValue.Text).value
        assertEquals(toolResultPreview(storedCanonical, 2048), preview)
        assertTrue("the preview stays valid UTF-8 inside the byte budget", preview.toByteArray(Charsets.UTF_8).size <= 2048)
        assertTrue(storedCanonical.startsWith(preview))
        assertTrue(
            "only the bounded preview rides the history",
            reference.toByteArray(Charsets.UTF_8).size < storedBytes.size,
        )

        val failedReference = history[4].text
        assertEquals("""{"error":"ARTIFACT_STORE_FAILED"}""", failedReference)
        assertEquals("""{"small":1}""", history[2].text)
    }

    @Test fun beyondTheAbsoluteOutputLimitNeverTouchesTheSink() = coreTest {
        val huge = JsonValue.obj("text" to JsonValue.text("x".repeat(1_048_600)))
        val model = ScriptedModel(
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.ToolCallDelta(0, "call-huge", "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("huge", stopReason = ProviderStopReason.TOOL_CALL))
            },
            Script { _, sink ->
                sink.emit(ProviderStreamEvent.TextDelta("done"))
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.STOP))
                ProviderResult.Success(ProviderStreamResult("done", stopReason = ProviderStopReason.STOP))
            },
        )
        val artifacts = RecordingArtifacts()
        val dispatch = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
            executeBehavior = { ToolDispatchResult.Success(huge, external = false) }
        }
        val result = ToolLoop(dispatch, artifacts).run(turn(), model, userHistory())
        assertTrue(result is ToolLoopOutcome.Completed)
        assertEquals("the sink is never asked to store beyond the absolute limit", 0, artifacts.stored.size)
        assertEquals("""{"error":"OUTPUT_TOO_LARGE"}""", model.requests[1][2].text)
        assertEquals("call-huge", model.requests[1][2].toolCallId)
    }

    @Test fun cancellationDuringArtifactStoreDoesNotStartNextStoreOrModelRequest() = coreTest {
        val first = JsonValue.obj("text" to JsonValue.text("first" + "粤𠮷".repeat(400)))
        val second = JsonValue.obj("text" to JsonValue.text("second" + "粤𠮷".repeat(400)))
        val outputs = mapOf("call-big-1" to first, "call-big-2" to second)
        val model = ScriptedModel(
            Script { _, sink ->
                outputs.keys.forEachIndexed { index, id ->
                    sink.emit(ProviderStreamEvent.ToolCallDelta(index, id, "function", "test_add", "{\"a\":1}", argumentsComplete = true))
                }
                sink.emit(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
                ProviderResult.Success(ProviderStreamResult("big", stopReason = ProviderStopReason.TOOL_CALL))
            },
        )
        val artifacts = CancellingArtifacts()
        val dispatch = TestDispatch().apply {
            prepareBehavior = { ToolPreparation.Ready(TestPrepared(it.callId, ToolAccess.READ, parallelSafe = true, resourceKey = null)) }
            executeBehavior = { prepared -> ToolDispatchResult.Success(checkNotNull(outputs[prepared.callId]), external = false) }
        }
        val loop = ToolLoop(dispatch, artifacts, ToolLoopLimits(maxCalls = 2))
        val outcome = async { loop.run(turn(), model, userHistory()) }
        val failure = runCatching { withTimeout(TEST) { outcome.await() } }.exceptionOrNull()

        assertTrue("the turn surfaces cancellation", failure is CancellationException)
        assertEquals("only the first store starts", 1, artifacts.stores.size)
        assertEquals("no follow-up request is started", 1, model.requests.size)
    }

    // ------------------------------------------------------------------ helpers

    private fun coreTest(block: suspend CoroutineScope.() -> Unit) = runTest {
        withTimeout(TEST) { block() }
    }

    private fun turn(): ToolLoopTurn = ToolLoopTurn(session(), "msg_loop", 1, setOf("test_add"))

    private fun userHistory() = listOf(ProviderMessage(ProviderRole.USER, "question"))

    private fun sumOutput(value: Int) = JsonValue.obj("sum" to JsonValue.integer(value.toLong()))

    private fun session(): ToolSession = ToolSession(
        ToolCaller(ToolOrigin.CHAT, "principal-test"),
        object : ToolExecutionGate {
            override val parallelSafe: Boolean = true

            override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult = run()
        },
        ToolTurnState(),
    )

    private class ScriptedModel(private val scripts: List<Script>) : ToolLoopModel {
        constructor(vararg scripts: Script) : this(scripts.toList())

        val requests = CopyOnWriteArrayList<List<ProviderMessage>>()

        override suspend fun request(history: List<ProviderMessage>, events: ProviderEventSink): ProviderResult<ProviderStreamResult> {
            val index = requests.size
            requests += history
            return scripts[index.coerceAtMost(scripts.size - 1)].body(history, events)
        }
    }

    private class TestDispatch : com.deepstudent.services.tools.api.ToolDispatchPort {
        val prepared = CopyOnWriteArrayList<String>()
        val executed = CopyOnWriteArrayList<String>()
        var prepareBehavior: (ToolInvocation) -> ToolPreparation = { ToolPreparation.Rejected("TOOL_NOT_FOUND") }
        var executeBehavior: suspend (TestPrepared) -> ToolDispatchResult = {
            ToolDispatchResult.Success(JsonValue.Object.EMPTY, external = false)
        }

        override fun prepare(session: ToolSession, invocation: ToolInvocation): ToolPreparation {
            prepared += invocation.callId
            return prepareBehavior(invocation)
        }

        override suspend fun execute(prepared: PreparedToolCall): ToolDispatchResult {
            val call = prepared as TestPrepared
            executed += call.callId
            return executeBehavior(call)
        }
    }

    private class TestPrepared(
        val callId: String,
        override val access: ToolAccess,
        override val parallelSafe: Boolean,
        override val resourceKey: String?,
        name: String = "test_add",
    ) : PreparedToolCall {
        override val descriptor: ToolDescriptor = ToolDescriptor(
            name,
            "test-owner",
            1,
            "",
            ToolSchema.unrestricted(),
            ToolPolicy("test.capability", setOf(ToolTarget.APP), access, ToolSensitivity.LOW, ToolProvenance.LOCAL),
        )
    }

    private class CancellingArtifacts : ToolArtifactSink {
        val stores = CopyOnWriteArrayList<ByteArray>()

        override suspend fun store(bytes: ByteArray): ToolArtifactRef {
            stores += bytes
            if (stores.size == 1) currentCoroutineContext().job.cancel()
            return ToolArtifactRef("att_test", "res_test", Digests.sha256Hex(bytes), bytes.size.toLong())
        }
    }

    private class RecordingArtifacts : ToolArtifactSink {
        val stored = CopyOnWriteArrayList<ByteArray>()
        var failFor: (ByteArray) -> Boolean = { false }

        override suspend fun store(bytes: ByteArray): ToolArtifactRef {
            stored += bytes
            if (failFor(bytes)) throw IllegalStateException("synthetic artifact failure")
            return ToolArtifactRef("att_test", "res_test", Digests.sha256Hex(bytes), bytes.size.toLong())
        }
    }

    private class Script(val body: suspend (List<ProviderMessage>, ProviderEventSink) -> ProviderResult<ProviderStreamResult>)

    private fun JsonValue.Object.text(key: String): String = (get(key) as JsonValue.Text).value

    private companion object {
        const val TEST = 15_000L
        const val OBSERVE = 3_000L
    }
}
