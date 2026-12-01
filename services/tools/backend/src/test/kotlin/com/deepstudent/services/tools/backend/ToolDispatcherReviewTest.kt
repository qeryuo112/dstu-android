package com.deepstudent.services.tools.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.services.tools.api.PreparedToolCall
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolApproval
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolDispatchCodes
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ToolDispatcherReviewTest {
    private val calls = AtomicInteger()

    private val sumHandler = ToolHandler { arguments ->
        calls.incrementAndGet()
        val objectValue = arguments as JsonValue.Object
        val left = (objectValue["a"] as JsonValue.Number).asLongOrNull()!!
        val right = (objectValue["b"] as JsonValue.Number).asLongOrNull()!!
        ToolHandlerResult.Success(JsonValue.obj("sum" to JsonValue.integer(left + right)))
    }

    @Test fun preparedTokenFromAnotherDispatcherIsRejectedWithoutExecuting() = runBlocking {
        val registry = ToolRegistry()
        registry.register(sumDescriptor(), sumHandler)
        val resolver = StaticResolver(defaultBinding())
        val first = ToolDispatcher(registry, resolver)
        val second = ToolDispatcher(registry, resolver)
        val session = ToolSession(ToolCaller(ToolOrigin.CHAT, "principal-1"), TestGate(), ToolTurnState())
        val prepared = ready(first.prepare(session, addInvocation()))

        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.PREPARED_INVALID), second.execute(prepared))
        assertEquals(0, calls.get())
        assertTrue(first.execute(prepared) is ToolDispatchResult.Success)
        assertEquals(1, calls.get())

        val fake = object : PreparedToolCall {
            override val descriptor: ToolDescriptor = sumDescriptor()
            override val resourceKey: String? = null
            override val access: ToolAccess = ToolAccess.NONE
            override val parallelSafe: Boolean = false
        }
        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.PREPARED_INVALID), first.execute(fake))
        assertEquals(1, calls.get())
    }

    @Test fun externalTaintIsReadAtExecutionNotPrepare() = runBlocking {
        val registry = ToolRegistry()
        registry.register(fetchDescriptor(), ToolHandler { ToolHandlerResult.Success(JsonValue.obj("value" to JsonValue.text("remote"))) })
        registry.register(highDescriptor(), ToolHandler { ToolHandlerResult.Success(JsonValue.obj("ok" to JsonValue.bool(true))) })
        val gate = TestGate()
        val dispatcher = ToolDispatcher(registry, StaticResolver(defaultBinding()))
        val session = ToolSession(ToolCaller(ToolOrigin.PLUGIN, "plugin-1"), gate, ToolTurnState())

        val highPrepared = ready(dispatcher.prepare(session, invocation("call-1", "test_high", JsonValue.obj())))
        assertTrue(
            dispatcher.execute(
                ready(dispatcher.prepare(session, invocation("call-2", "test_fetch", JsonValue.obj()))),
            ) is ToolDispatchResult.Success,
        )
        assertTrue(session.turn.isExternal())
        dispatcher.execute(highPrepared)
        assertTrue(gate.approvals.last().externalReapproval)

        val freshTurn = ToolSession(ToolCaller(ToolOrigin.PLUGIN, "plugin-1"), gate, ToolTurnState())
        dispatcher.execute(ready(dispatcher.prepare(freshTurn, invocation("call-3", "test_high", JsonValue.obj()))))
        assertFalse(gate.approvals.last().externalReapproval)
    }

    @Test fun gateCallbackCannotRunHandlerTwice() = runBlocking {
        val registry = ToolRegistry()
        registry.register(sumDescriptor(), sumHandler)
        val dispatcher = ToolDispatcher(registry, StaticResolver(defaultBinding()))
        val session = ToolSession(ToolCaller(ToolOrigin.CHAT, "principal-1"), DoubleGate(), ToolTurnState())
        val result = dispatcher.execute(ready(dispatcher.prepare(session, addInvocation())))
        assertEquals(1, calls.get())
        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.PREPARED_REUSED), result)
    }

    @Test fun handlerFailureCodeIsSanitizedAndNotLogged() = runBlocking {
        val sentinel = "synthetic-only: arguments must not enter logs"
        val registry = ToolRegistry()
        registry.register(sumDescriptor(), ToolHandler { ToolHandlerResult.Failure(sentinel) })
        val logger = RecordingLogger()
        val dispatcher = ToolDispatcher(registry, StaticResolver(defaultBinding()), logger)
        val session = ToolSession(ToolCaller(ToolOrigin.CHAT, "principal-1"), TestGate(), ToolTurnState())
        val result = dispatcher.execute(ready(dispatcher.prepare(session, addInvocation())))

        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.EXECUTION_FAILED), result)
        val code = (result as ToolDispatchResult.Failure).code
        assertTrue(Regex("[A-Z][A-Z0-9_]{0,63}").matches(code))
        assertFalse(logger.records.any { it.fields.canonical().contains(sentinel) })
        assertTrue(
            logger.records.all { record ->
                val outcome = record.fields["outcome"] as? JsonValue.Text
                outcome != null && Regex("[a-z_]+|[A-Z][A-Z0-9_]{0,63}").matches(outcome.value)
            },
        )
    }

    @Test fun gateFailureCodeIsSanitized() = runBlocking {
        val registry = ToolRegistry()
        registry.register(sumDescriptor(), sumHandler)
        val dispatcher = ToolDispatcher(registry, StaticResolver(defaultBinding()))
        val session = ToolSession(ToolCaller(ToolOrigin.CHAT, "principal-1"), InvalidCodeGate(), ToolTurnState())
        val result = dispatcher.execute(ready(dispatcher.prepare(session, addInvocation())))
        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.EXECUTION_FAILED), result)
        assertEquals(0, calls.get())
    }

    private fun descriptor(name: String, schema: ToolSchema, sensitivity: ToolSensitivity, provenance: ToolProvenance) = ToolDescriptor(
        name = name,
        owner = "script",
        version = 1,
        description = "test tool",
        input = schema,
        policy = ToolPolicy("test.capability", setOf(ToolTarget.APP), ToolAccess.NONE, sensitivity, provenance),
    )

    private fun sumDescriptor() = descriptor("test_sum", ToolSchema.signedIntegerPair("a", "b"), ToolSensitivity.LOW, ToolProvenance.LOCAL)

    private fun fetchDescriptor() = descriptor("test_fetch", ToolSchema.unrestricted(), ToolSensitivity.MEDIUM, ToolProvenance.EXTERNAL)

    private fun highDescriptor() = descriptor("test_high", ToolSchema.unrestricted(), ToolSensitivity.HIGH, ToolProvenance.LOCAL)

    private fun addInvocation() = invocation("call-1", "test_sum", JsonValue.obj("a" to JsonValue.integer(2), "b" to JsonValue.integer(3)))

    private fun invocation(callId: String, name: String, arguments: JsonValue) = ToolInvocation(callId, name, arguments)

    private fun defaultBinding() = ToolBinding(ToolTarget.APP, 4242, null, 5_000, 65_536)

    private fun ready(preparation: ToolPreparation) = (preparation as ToolPreparation.Ready).call

    private class StaticResolver(private val binding: ToolBinding) : ToolBindingResolver {
        override fun resolve(caller: ToolCaller, descriptor: ToolDescriptor, arguments: JsonValue): ToolBinding = binding
    }

    private class TestGate : ToolExecutionGate {
        val approvals = mutableListOf<ToolApproval>()

        override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult {
            approvals += approval
            return run()
        }
    }

    private class DoubleGate : ToolExecutionGate {
        override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult {
            run()
            return run()
        }
    }

    private class InvalidCodeGate : ToolExecutionGate {
        override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult =
            ToolDispatchResult.Failure("synthetic-only: gate text")
    }

    private class RecordingLogger : Logger {
        val records = mutableListOf<LogRecord>()

        override fun log(record: LogRecord) {
            records += record
        }
    }
}
