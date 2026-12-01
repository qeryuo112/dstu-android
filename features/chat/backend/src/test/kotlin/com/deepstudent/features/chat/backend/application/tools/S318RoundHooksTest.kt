package com.deepstudent.features.chat.backend.application.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderMessage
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
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class S318RoundHooksTest {
    @Test fun orderedResultsPublishAsOneBatchBeforeSecondModelRequest() = runTest {
        val dispatch = RecordingDispatch()
        val published = mutableListOf<List<ToolRoundResult>>()
        val model = TwoRoundModel { history ->
            val batch = published.single()
            assertEquals(listOf("call-A", "call-B"), batch.map { it.declaration.callId })
            assertEquals(listOf("{\"a\":1,\"b\":2}", "{\"a\":5,\"b\":6}"), batch.map { it.declaration.arguments?.literal() })
            assertEquals(listOf(sum(3), sum(11)), batch.map { it.payload })
            assertEquals(listOf(null, null), batch.map { it.error })
            val replies = history.filter { it.role == ProviderRole.TOOL }
            assertEquals(listOf("call-A", "call-B"), replies.map { it.toolCallId })
            assertEquals(listOf("{\"sum\":3}", "{\"sum\":11}"), replies.map { it.text })
        }
        val result = runLoop(
            dispatch,
            model,
            ToolLoopRoundHooks(publishToolBatch = { round, batch ->
                assertEquals(0, round)
                published += batch
            }),
        )
        assertTrue(result is ToolLoopOutcome.Completed)
        assertEquals(2, model.requests)
        assertEquals(1, published.size)
    }

    @Test fun refusedToolBatchDoesNotPrepareExecuteOrPublishEitherCall() = runTest {
        val dispatch = RecordingDispatch()
        val model = TwoRoundModel()
        val refusal = IllegalStateException("fixed batch refusal")
        var published = 0
        val thrown = runCatching {
            runLoop(
                dispatch,
                model,
                ToolLoopRoundHooks(
                    beforeToolBatch = { count ->
                        assertEquals(2, count)
                        throw refusal
                    },
                    publishToolBatch = { _, _ -> published++ },
                ),
            )
        }.exceptionOrNull()
        assertSame(refusal, thrown)
        assertEquals(emptyList<String>(), dispatch.prepared)
        assertEquals(emptyList<String>(), dispatch.executed)
        assertEquals(0, published)
        assertEquals(1, model.requests)
    }

    @Test fun refusedContinuationLeavesPublishedBatchAndDoesNotCallModelAgain() = runTest {
        val dispatch = RecordingDispatch()
        val model = TwoRoundModel()
        val refusal = IllegalStateException("fixed continuation refusal")
        val batches = mutableListOf<List<String>>()
        val thrown = runCatching {
            runLoop(
                dispatch,
                model,
                ToolLoopRoundHooks(
                    beforeRequest = { history ->
                        if (model.requests == 1) {
                            assertEquals(listOf(listOf("call-A", "call-B")), batches)
                            assertEquals(listOf("call-A", "call-B"), history.mapNotNull { it.toolCallId })
                            throw refusal
                        }
                    },
                    publishToolBatch = { _, batch -> batches += batch.map { it.declaration.callId } },
                ),
            )
        }.exceptionOrNull()
        assertSame(refusal, thrown)
        assertEquals(listOf(listOf("call-A", "call-B")), batches)
        assertEquals(1, model.requests)
    }

    private suspend fun runLoop(dispatch: RecordingDispatch, model: TwoRoundModel, hooks: ToolLoopRoundHooks): ToolLoopOutcome {
        val session = ToolSession(ToolCaller(ToolOrigin.CHAT, "test-only"), NoApproval, ToolTurnState())
        val turn = ToolLoopTurn(session, "msg_round_hooks", 1, setOf(TOOL))
        val loop = ToolLoop(dispatch, ToolArtifactSink { error("small results must not become artifacts") })
        return loop.run(turn, model, listOf(ProviderMessage(ProviderRole.USER, "question")), hooks)
    }

    private class TwoRoundModel(private val onSecond: (List<ProviderMessage>) -> Unit = {}) : ToolLoopModel {
        var requests = 0
            private set

        override suspend fun request(history: List<ProviderMessage>, events: ProviderEventSink): ProviderResult<ProviderStreamResult> {
            val reason = when (++requests) {
                1 -> {
                    events.emit(
                        ProviderStreamEvent.ToolCallDelta(0, "call-A", "function", TOOL, "{\"a\":1,\"b\":2}", argumentsComplete = true),
                    )
                    events.emit(
                        ProviderStreamEvent.ToolCallDelta(1, "call-B", "function", TOOL, "{\"a\":5,\"b\":6}", argumentsComplete = true),
                    )
                    ProviderStopReason.TOOL_CALL
                }

                2 -> {
                    onSecond(history)
                    ProviderStopReason.STOP
                }

                else -> error("unexpected model request")
            }
            events.emit(ProviderStreamEvent.Completed(reason))
            return ProviderResult.Success(ProviderStreamResult("", stopReason = reason))
        }
    }

    private class RecordingDispatch : ToolDispatchPort {
        val prepared = mutableListOf<String>()
        val executed = mutableListOf<String>()

        override fun prepare(session: ToolSession, invocation: ToolInvocation): ToolPreparation {
            prepared += invocation.callId
            return ToolPreparation.Ready(Prepared(invocation.callId))
        }

        override suspend fun execute(prepared: PreparedToolCall): ToolDispatchResult {
            val id = (prepared as Prepared).id
            executed += id
            return ToolDispatchResult.Success(sum(if (id == "call-A") 3L else 11L), external = false)
        }
    }

    private class Prepared(val id: String) : PreparedToolCall {
        override val access = ToolAccess.NONE
        override val parallelSafe = false
        override val resourceKey: String? = null
        override val descriptor = ToolDescriptor(
            TOOL,
            "test-owner",
            1,
            "",
            ToolSchema.unrestricted(),
            ToolPolicy("test.capability", setOf(ToolTarget.APP), access, ToolSensitivity.LOW, ToolProvenance.LOCAL),
        )
    }

    private object NoApproval : ToolExecutionGate {
        override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult =
            error("the in-memory dispatch must not enter the approval gate")
    }

    private companion object {
        const val TOOL = "test_add"
        fun sum(value: Long) = JsonValue.obj("sum" to JsonValue.integer(value))
    }
}
