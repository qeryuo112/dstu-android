package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ConnectorOperation
import com.deepstudent.features.chat.api.ConnectorOperationState
import com.deepstudent.features.chat.api.ConnectorOutcome
import com.deepstudent.features.chat.api.connectorIdempotencyKey
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTurnState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class S317ConnectorDispatchTest {
    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
    }

    @Test fun approvedSubmissionPersistsCommittedAndReplaysIdempotently(): Unit = runBlocking {
        val fixture = S317ConnectorFixture()
        try {
            val effectCalls = AtomicInteger()
            val stateAtEffect = CompletableDeferred<String?>()
            val hashAtEffect = CompletableDeferred<String?>()
            val previewAtEffect = CompletableDeferred<String?>()
            val keyAtEffect = CompletableDeferred<String?>()
            val serializedAtEffect = CompletableDeferred<String>()
            val claimedOperationId = CompletableDeferred<String>()
            val tool = fixture.tool { operation, serialized ->
                val observed = fixture.read()
                stateAtEffect.complete(observed?.state?.wire)
                hashAtEffect.complete(observed?.payload?.requestPayloadHash)
                previewAtEffect.complete(observed?.payload?.preview?.serialized)
                keyAtEffect.complete(observed?.payload?.idempotencyKey)
                serializedAtEffect.complete(serialized)
                claimedOperationId.complete(operation.operationId)
                effectCalls.incrementAndGet()
                ConnectorOutcome.Committed("synthetic-receipt-1", JsonValue.obj("ok" to JsonValue.bool(true)))
            }
            assertEquals(0, effectCalls.get())
            fixture.draft()
            val drawn = requireNotNull(fixture.read())
            assertEquals(ConnectorOperationState.DRAFT, drawn.state)
            assertNull(drawn.payload.requestPayloadHash)
            assertNull(drawn.payload.externalOperationId)
            assertEquals(fixture.spec.preview.sha256, drawn.payload.previewSha256)

            val firstResult = CompletableDeferred<ToolDispatchResult>()
            val secondResult = CompletableDeferred<ToolDispatchResult>()
            val controller = fixture.start(
                RuntimeTaskHandler { context, _ ->
                    val session = fixture.session(context, tool)
                    firstResult.complete(execute(tool, session, fixture.invocation("call-1")))
                    secondResult.complete(
                        execute(tool, session, fixture.invocation("call-2", idempotencyKey = "model-supplied-key")),
                    )
                },
            )

            val firstTicket = fixture.ticket()
            val pending = requireNotNull(fixture.read())
            assertEquals(ConnectorOperationState.DRAFT, pending.state)
            val pendingTimes = fixture.rawTimestamps()
            assertNull(pendingTimes["confirmed_at"])
            assertNull(pendingTimes["submitted_at"])
            assertNull(pendingTimes["resolved_at"])
            assertNull(pendingTimes["request_payload_hash"])
            assertEquals("APP", firstTicket.binding.target.value)
            assertEquals(Process.myUid(), firstTicket.binding.uid)
            assertEquals("connector.s317-fixture", firstTicket.binding.resource.value)
            assertEquals(0, effectCalls.get())
            assertTrue(fixture.base.broker.decide(firstTicket.address, true))

            val firstOutcome = withTimeout(10_000) { firstResult.await() }
            if (firstOutcome !is ToolDispatchResult.Success) {
                throw AssertionError(
                    "expected committed success, stateAtEffect=${stateAtEffect.getCompleted()} " +
                        "hashAtEffect=${hashAtEffect.getCompleted()} outcome=$firstOutcome",
                )
            }
            val effectSerialized = serializedAtEffect.getCompleted()
            assertEquals("submitting", stateAtEffect.getCompleted())
            assertEquals(fixture.spec.preview.sha256, hashAtEffect.getCompleted())
            assertEquals(fixture.spec.preview.serialized, effectSerialized)
            assertEquals(fixture.spec.preview.serialized, previewAtEffect.getCompleted())
            assertEquals(Digests.sha256HexUtf8(effectSerialized), hashAtEffect.getCompleted())
            assertEquals(connectorIdempotencyKey(fixture.spec.operationId, fixture.spec.preview.sha256), keyAtEffect.getCompleted())
            assertEquals(fixture.spec.operationId, claimedOperationId.getCompleted())
            assertEquals(1, effectCalls.get())
            assertEquals(
                JsonValue.obj(
                    "operation_id" to JsonValue.text(fixture.spec.operationId),
                    "state" to JsonValue.text("committed"),
                    "external_operation_id" to JsonValue.text("synthetic-receipt-1"),
                    "evidence" to JsonValue.obj("ok" to JsonValue.bool(true)),
                    "idempotent_replay" to JsonValue.bool(false),
                ),
                firstOutcome.output,
            )

            val committed = requireNotNull(fixture.read())
            val systemKey = fixture.rawColumns()["idempotency_key"]
            assertEquals(connectorIdempotencyKey(fixture.spec.operationId, fixture.spec.preview.sha256), systemKey)
            assertEquals(ConnectorOperationState.COMMITTED, committed.state)
            assertEquals("synthetic-receipt-1", committed.payload.externalOperationId)
            assertEquals(fixture.spec.preview.sha256, committed.payload.requestPayloadHash)
            assertEquals(JsonValue.obj("ok" to JsonValue.bool(true)), committed.payload.evidence)
            assertNotNull(committed.timing.confirmedAt)
            assertNotNull(committed.timing.submittedAt)
            assertNotNull(committed.timing.resolvedAt)

            val secondTicket = withTimeout(10_000) {
                fixture.base.broker.pending().first { list ->
                    list.size == 1 && list.single().address.id != firstTicket.address.id
                }.single()
            }
            assertFalse(fixture.base.broker.decide(firstTicket.address, true))
            assertEquals(1, effectCalls.get())
            assertTrue(fixture.base.broker.decide(secondTicket.address, true))

            val secondOutcome = withTimeout(10_000) { secondResult.await() }
            assertTrue("replay -> $secondOutcome", secondOutcome is ToolDispatchResult.Success)
            assertEquals(
                JsonValue.obj(
                    "operation_id" to JsonValue.text(fixture.spec.operationId),
                    "state" to JsonValue.text("committed"),
                    "external_operation_id" to JsonValue.text("synthetic-receipt-1"),
                    "evidence" to JsonValue.obj("ok" to JsonValue.bool(true)),
                    "idempotent_replay" to JsonValue.bool(true),
                ),
                (secondOutcome as ToolDispatchResult.Success).output,
            )
            assertEquals(1, effectCalls.get())
            assertEquals(systemKey, fixture.rawColumns()["idempotency_key"])
            assertEquals("committed", fixture.rawColumns()["state"])

            val snapshot = fixture.terminal(controller)
            assertEquals(RuntimeState.COMPLETED, snapshot.state)
            val expected = listOf(
                firstTicket.operation.value,
                "APPROVED",
                "authorized",
                "returned",
                secondTicket.operation.value,
                "APPROVED",
                "authorized",
                "returned",
            )
            assertEquals(expected, fixture.auditCodes(firstTicket.address.task))
            val byId = fixture.approvals(firstTicket.address.task).associateBy { it.id }
            assertEquals(2, byId.size)
            for ((ticket, state) in listOf(
                firstTicket to RuntimeApprovalState.APPROVED,
                secondTicket to RuntimeApprovalState.APPROVED,
            )) {
                val row = byId.getValue(ticket.address.id)
                assertEquals(ticket.operation, row.operation)
                assertEquals(ticket.binding, row.binding)
                assertEquals(state, row.state)
            }
        } finally {
            fixture.close()
        }
    }

    @Test fun misBoundAndDeniedRequestsNeverRunTheEffect(): Unit = runBlocking {
        val fixture = S317ConnectorFixture()
        try {
            val effectCalls = AtomicInteger()
            val tool = fixture.tool { _, _ ->
                effectCalls.incrementAndGet()
                ConnectorOutcome.Committed("should-not-run", JsonValue.obj())
            }
            fixture.draft()
            val preRejects = CompletableDeferred<List<ToolPreparation>>()
            val result = CompletableDeferred<ToolDispatchResult>()
            val controller = fixture.start(
                RuntimeTaskHandler { context, _ ->
                    val gate = S317CapabilityGate(fixture.base.broker, context)
                    val turn = ToolTurnState()
                    preRejects.complete(
                        listOf(
                            tool.dispatcher.prepare(
                                ToolSession(tool.caller, gate, turn),
                                fixture.invocation("pre-op", operationId = "wrong-operation"),
                            ),
                            tool.dispatcher.prepare(
                                ToolSession(tool.caller, gate, turn),
                                fixture.invocation("pre-sha", previewSha256 = "0".repeat(64)),
                            ),
                            tool.dispatcher.prepare(
                                ToolSession(ToolCaller(ToolOrigin.CHAT, "other-caller"), gate, turn),
                                fixture.invocation("pre-caller"),
                            ),
                            tool.dispatcher.prepare(
                                ToolSession(tool.caller, gate, turn),
                                fixture.invocation("pre-session", extraFields = mapOf("session_id" to "different-session")),
                            ),
                        ),
                    )
                    val prepared = tool.dispatcher.prepare(ToolSession(tool.caller, gate, turn), fixture.invocation("valid-1"))
                    result.complete(tool.dispatcher.execute((prepared as ToolPreparation.Ready).call))
                },
            )
            for (preparation in withTimeout(10_000) { preRejects.await() }) {
                assertTrue("$preparation", preparation is ToolPreparation.Rejected)
                assertEquals("TARGET_UNAVAILABLE", (preparation as ToolPreparation.Rejected).code)
            }
            val ticket = fixture.ticket()
            assertTrue(fixture.base.broker.decide(ticket.address, false))
            assertEquals(ToolDispatchResult.Failure("DENIED"), withTimeout(10_000) { result.await() })
            assertEquals(0, effectCalls.get())
            val drawn = requireNotNull(fixture.read())
            assertEquals(ConnectorOperationState.DRAFT, drawn.state)
            assertNull(drawn.payload.requestPayloadHash)
            val times = fixture.rawTimestamps()
            assertNull(times["confirmed_at"])
            assertNull(times["submitted_at"])
            assertNull(times["resolved_at"])
            val approvals = fixture.approvals(ticket.address.task)
            assertEquals(1, approvals.size)
            val denial = approvals.single()
            assertEquals(ticket.address.id, denial.id)
            assertEquals(ticket.operation, denial.operation)
            assertEquals(ticket.binding, denial.binding)
            assertEquals(RuntimeApprovalState.DENIED, denial.state)
            assertEquals(listOf(ticket.operation.value, "DENIED", "denied"), fixture.auditCodes(ticket.address.task))
            assertFalse(fixture.base.broker.decide(ticket.address, true))
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(controller).state)
        } finally {
            fixture.close()
        }
    }

    @Test fun approvedExecutionTimeoutWritesUnknownAndDoesNotReplay(): Unit = runBlocking {
        val fixture = S317ConnectorFixture()
        try {
            val effectCalls = AtomicInteger()
            val finalized = AtomicInteger()
            val sawSubmitting = AtomicInteger()
            val tool = fixture.tool(
                effect = { _, _ ->
                    if (fixture.read()?.state == ConnectorOperationState.SUBMITTING) sawSubmitting.incrementAndGet()
                    effectCalls.incrementAndGet()
                    try {
                        awaitCancellation()
                    } finally {
                        finalized.incrementAndGet()
                    }
                },
                binding = fixture.binding.copy(durationMillis = 1_000),
            )
            fixture.draft()
            val firstResult = CompletableDeferred<ToolDispatchResult>()
            val secondResult = CompletableDeferred<ToolDispatchResult>()
            val controller = fixture.start(
                RuntimeTaskHandler { context, _ ->
                    val session = fixture.session(context, tool)
                    firstResult.complete(execute(tool, session, fixture.invocation("timeout-1")))
                    secondResult.complete(execute(tool, session, fixture.invocation("timeout-2")))
                },
            )
            val first = fixture.ticket()
            assertTrue(fixture.base.broker.decide(first.address, true))
            assertEquals(ToolDispatchResult.Failure("EXECUTION_TIMEOUT"), withTimeout(10_000) { firstResult.await() })
            assertEquals(1, effectCalls.get())
            assertEquals(1, sawSubmitting.get())
            assertEquals(1, finalized.get())
            val unknown = requireNotNull(fixture.read())
            assertEquals(ConnectorOperationState.OUTCOME_UNKNOWN, unknown.state)
            assertEquals(fixture.spec.preview.sha256, unknown.payload.requestPayloadHash)
            assertNull(unknown.payload.evidence)
            assertNull(unknown.payload.externalOperationId)
            assertNull(unknown.timing.resolvedAt)

            val second = withTimeout(10_000) {
                fixture.base.broker.pending().first { list ->
                    list.size == 1 && list.single().address.id != first.address.id
                }.single()
            }
            assertTrue(fixture.base.broker.decide(second.address, true))
            assertEquals(ToolDispatchResult.Failure("OUTCOME_UNKNOWN"), withTimeout(10_000) { secondResult.await() })
            assertEquals(1, effectCalls.get())
            val stillUnknown = requireNotNull(fixture.read())
            assertEquals(ConnectorOperationState.OUTCOME_UNKNOWN, stillUnknown.state)
            assertEquals(fixture.spec.preview.sha256, stillUnknown.payload.requestPayloadHash)
            assertNull(stillUnknown.payload.evidence)
            assertNull(stillUnknown.payload.externalOperationId)
            assertNull(stillUnknown.timing.resolvedAt)

            val snapshot = fixture.terminal(controller)
            assertEquals(RuntimeState.COMPLETED, snapshot.state)
            assertEquals(
                listOf(
                    first.operation.value,
                    "APPROVED",
                    "authorized",
                    "execution_timeout",
                    second.operation.value,
                    "APPROVED",
                    "authorized",
                    "returned",
                ),
                fixture.auditCodes(first.address.task),
            )
            val timeoutRows = fixture.approvals(first.address.task).associateBy { it.id }
            assertEquals(2, timeoutRows.size)
            for ((ticket, state) in listOf(
                first to RuntimeApprovalState.APPROVED,
                second to RuntimeApprovalState.APPROVED,
            )) {
                val row = timeoutRows.getValue(ticket.address.id)
                assertEquals(ticket.operation, row.operation)
                assertEquals(ticket.binding, row.binding)
                assertEquals(state, row.state)
            }
            assertFalse(fixture.base.broker.decide(first.address, true))
            assertFalse(fixture.base.broker.decide(second.address, true))
        } finally {
            fixture.close()
        }
    }

    @Test fun corruptedStoredPreviewFailsClosedWithoutRepair(): Unit = runBlocking {
        val fixture = S317ConnectorFixture()
        try {
            val effectCalls = AtomicInteger()
            val tool = fixture.tool { _, _ ->
                effectCalls.incrementAndGet()
                ConnectorOutcome.Committed("should-not-run", JsonValue.obj())
            }
            fixture.draft()
            val original = fixture.rawColumns()
            fixture.corruptPreview()
            val result = CompletableDeferred<ToolDispatchResult>()
            val controller = fixture.start(
                RuntimeTaskHandler { context, _ ->
                    val session = fixture.session(context, tool)
                    result.complete(execute(tool, session, fixture.invocation("corrupt-1")))
                },
            )
            val ticket = fixture.ticket()
            assertTrue(fixture.base.broker.decide(ticket.address, true))
            assertEquals(ToolDispatchResult.Failure("EXECUTION_FAILED"), withTimeout(10_000) { result.await() })
            assertEquals(0, effectCalls.get())
            val after = fixture.rawColumns()
            assertEquals("draft", after["state"])
            assertEquals(original["preview_sha256"], after["preview_sha256"])
            assertEquals("{not-json", after["preview_json"])
            val times = fixture.rawTimestamps()
            assertNull(times["confirmed_at"])
            assertNull(times["submitted_at"])
            assertNull(times["resolved_at"])
            assertNull(times["request_payload_hash"])
            val row = fixture.approvals(ticket.address.task).single { it.id == ticket.address.id }
            assertEquals(ticket.operation, row.operation)
            assertEquals(ticket.binding, row.binding)
            assertEquals(RuntimeApprovalState.APPROVED, row.state)
            assertEquals(
                listOf(ticket.operation.value, "APPROVED", "authorized", "returned"),
                fixture.auditCodes(ticket.address.task),
            )
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(controller).state)
            assertFalse(fixture.base.broker.decide(ticket.address, true))
        } finally {
            fixture.close()
        }
    }

    private suspend fun execute(
        tool: S317ConnectorTool,
        session: com.deepstudent.services.tools.api.ToolSession,
        invocation: com.deepstudent.services.tools.api.ToolInvocation,
    ): ToolDispatchResult {
        val prepared = tool.dispatcher.prepare(session, invocation)
        check(prepared is ToolPreparation.Ready) { "prepare rejected: $prepared" }
        return tool.dispatcher.execute(prepared.call)
    }
}
