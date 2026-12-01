package com.deepstudent.services.tools.backend

import com.deepstudent.core.common.json.JsonValue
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ToolDispatcherTest {
    private val calls = AtomicInteger()
    private val sumHandler = ToolHandler { arguments ->
        calls.incrementAndGet()
        val objectValue = arguments as JsonValue.Object
        val left = (objectValue["a"] as JsonValue.Number).asLongOrNull()!!
        val right = (objectValue["b"] as JsonValue.Number).asLongOrNull()!!
        ToolHandlerResult.Success(JsonValue.obj("sum" to JsonValue.integer(left + right)))
    }

    @Test fun invalidInvocationAndArgumentsReachNoGateOrHandler() {
        val fixture = fixture(sumDescriptor(), sumHandler)
        val session = fixture.session()
        assertEquals(ToolDispatchCodes.TOOL_NOT_FOUND, rejected(fixture.dispatcher.prepare(session, invocation(name = "missing"))))
        assertEquals(ToolDispatchCodes.TOOL_NAME_INVALID, rejected(fixture.dispatcher.prepare(session, invocation(name = "bad name!"))))
        assertEquals(ToolDispatchCodes.CALL_ID_INVALID, rejected(fixture.dispatcher.prepare(session, invocation(callId = "bad id"))))
        assertEquals(
            ToolDispatchCodes.ARGUMENTS_INVALID,
            rejected(fixture.dispatcher.prepare(session, invocation(arguments = JsonValue.Object.EMPTY))),
        )
        assertEquals(
            ToolDispatchCodes.ARGUMENTS_TOO_DEEP,
            rejected(fixture.dispatcher.prepare(session, invocation(arguments = nested(40)))),
        )
        assertTrue(fixture.gate.approvals.isEmpty())
        assertEquals(0, calls.get())
    }

    @Test fun unavailableOrInvalidBindingReachesNoGateOrHandler() {
        val fixture = fixture(sumDescriptor(), sumHandler)
        fixture.resolver.binding = null
        assertEquals(ToolDispatchCodes.TARGET_UNAVAILABLE, rejected(fixture.dispatcher.prepare(fixture.session(), addInvocation())))
        fixture.resolver.binding = defaultBinding()
        fixture.resolver.throwOnResolve = true
        assertEquals(ToolDispatchCodes.TARGET_UNAVAILABLE, rejected(fixture.dispatcher.prepare(fixture.session(), addInvocation())))
        assertTrue(fixture.gate.approvals.isEmpty())
        assertEquals(0, calls.get())
    }

    @Test fun approvedRegisteredSumRunsThroughGateUnchanged() = runBlocking {
        val fixture = fixture(sumDescriptor(), sumHandler)
        val prepared = ready(fixture.dispatcher.prepare(fixture.session(), addInvocation()))
        assertEquals(fixture.descriptor, prepared.descriptor)
        assertNull(prepared.resourceKey)
        assertEquals(ToolAccess.NONE, prepared.access)
        assertFalse(prepared.parallelSafe)
        val result = fixture.dispatcher.execute(prepared)
        assertEquals(ToolDispatchResult.Success(JsonValue.obj("sum" to JsonValue.integer(5)), false), result)
        assertEquals(1, calls.get())
        val approval = fixture.gate.approvals.single()
        assertEquals(fixture.descriptor, approval.descriptor)
        assertEquals(defaultBinding(), approval.binding)
        assertFalse(approval.externalReapproval)
        assertTrue(Regex("[0-9a-f]{64}").matches(approval.fingerprint))
    }

    @Test fun deniedOrCancelledGateNeverCallsHandler() = runBlocking {
        val denied = fixture(sumDescriptor(), sumHandler)
        denied.gate.allow = false
        val deniedResult = denied.dispatcher.execute(ready(denied.dispatcher.prepare(denied.session(), addInvocation())))
        assertEquals(ToolDispatchResult.Failure("DENIED_BY_TEST"), deniedResult)
        assertEquals(0, calls.get())

        val cancelled = fixture(sumDescriptor(), sumHandler)
        cancelled.gate.cancel = true
        var cancellation: Throwable? = null
        try {
            cancelled.dispatcher.execute(ready(cancelled.dispatcher.prepare(cancelled.session(), addInvocation())))
        } catch (failure: CancellationException) {
            cancellation = failure
        }
        assertTrue(cancellation is CancellationException)
        assertEquals(0, calls.get())
    }

    @Test fun preparedIsSingleUseAndDuplicateCallIdIsRejected() = runBlocking {
        val fixture = fixture(sumDescriptor(), sumHandler)
        val session = fixture.session()
        val prepared = ready(fixture.dispatcher.prepare(session, addInvocation(callId = "call-1")))
        assertTrue(fixture.dispatcher.execute(prepared) is ToolDispatchResult.Success)
        assertEquals(
            ToolDispatchResult.Failure(ToolDispatchCodes.PREPARED_REUSED),
            fixture.dispatcher.execute(prepared),
        )
        assertEquals(
            ToolDispatchCodes.DUPLICATE_CALL,
            rejected(fixture.dispatcher.prepare(session, addInvocation(callId = "call-1"))),
        )
        assertEquals(1, calls.get())
    }

    @Test fun staleEntryDuringApprovalRunsNoHandler() = runBlocking {
        val fixture = fixture(sumDescriptor(), sumHandler)
        fixture.gate.action = {
            fixture.registry.unregister(fixture.handle)
            fixture.registry.register(fixture.descriptor, sumHandler)
        }
        val result = fixture.dispatcher.execute(ready(fixture.dispatcher.prepare(fixture.session(), addInvocation())))
        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.STALE_ENTRY), result)
        assertEquals(0, calls.get())
    }

    @Test fun resolverBindingChangeDuringApprovalRunsNoHandler() = runBlocking {
        val fixture = fixture(sumDescriptor(), sumHandler)
        fixture.gate.action = { fixture.resolver.binding = defaultBinding().copy(uid = 9001) }
        val result = fixture.dispatcher.execute(ready(fixture.dispatcher.prepare(fixture.session(), addInvocation())))
        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.BINDING_CHANGED), result)
        assertEquals(0, calls.get())
    }

    @Test fun parallelSafeOnlyForLocalLowNoWrite() {
        val local = fixture(sumDescriptor(), sumHandler)
        local.gate.parallel = true
        assertTrue(ready(local.dispatcher.prepare(local.session(), addInvocation())).parallelSafe)

        val write = fixture(sumDescriptor(access = ToolAccess.WRITE), sumHandler, binding = defaultBinding().copy(resourceKey = "res-1"))
        write.gate.parallel = true
        assertFalse(ready(write.dispatcher.prepare(write.session(), addInvocation())).parallelSafe)

        val gated = fixture(sumDescriptor(), sumHandler)
        assertFalse(ready(gated.dispatcher.prepare(gated.session(), addInvocation())).parallelSafe)
    }

    private fun descriptor(
        name: String,
        schema: ToolSchema,
        access: ToolAccess,
        sensitivity: ToolSensitivity,
        provenance: ToolProvenance,
    ) = ToolDescriptor(
        name = name,
        owner = "script",
        version = 1,
        description = "test tool",
        input = schema,
        policy = ToolPolicy(
            capability = "test.capability",
            targets = setOf(ToolTarget.APP),
            access = access,
            sensitivity = sensitivity,
            provenance = provenance,
        ),
    )

    private fun sumDescriptor(access: ToolAccess = ToolAccess.NONE) =
        descriptor("test_sum", ToolSchema.signedIntegerPair("a", "b"), access, ToolSensitivity.LOW, ToolProvenance.LOCAL)

    private fun addInvocation(callId: String = "call-1") = invocation(callId = callId)

    private fun invocation(
        callId: String = "call-1",
        name: String = "test_sum",
        arguments: JsonValue = JsonValue.obj("a" to JsonValue.integer(2), "b" to JsonValue.integer(3)),
    ) = ToolInvocation(callId, name, arguments)

    private fun nested(depth: Int): JsonValue {
        var current: JsonValue = JsonValue.integer(1)
        repeat(depth) { current = JsonValue.obj("n" to current) }
        return current
    }

    private fun defaultBinding() = ToolBinding(ToolTarget.APP, 4242, null, 5_000, 65_536)

    private fun rejected(preparation: ToolPreparation): String = (preparation as ToolPreparation.Rejected).code

    private fun ready(preparation: ToolPreparation): PreparedToolCall = (preparation as ToolPreparation.Ready).call

    private fun fixture(descriptor: ToolDescriptor, handler: ToolHandler, binding: ToolBinding? = defaultBinding()): Fixture {
        val registry = ToolRegistry()
        val handle = registry.register(descriptor, handler)
        val resolver = MutableResolver(binding)
        val gate = TestGate()
        return Fixture(registry, resolver, gate, ToolDispatcher(registry, resolver), descriptor, handle)
    }

    private class Fixture(
        val registry: ToolRegistry,
        val resolver: MutableResolver,
        val gate: TestGate,
        val dispatcher: ToolDispatcher,
        val descriptor: ToolDescriptor,
        val handle: ToolHandle,
    ) {
        fun session(origin: ToolOrigin = ToolOrigin.CHAT, principal: String = "principal-1"): ToolSession =
            ToolSession(ToolCaller(origin, principal), gate, ToolTurnState())
    }

    private class MutableResolver(var binding: ToolBinding?) : ToolBindingResolver {
        var throwOnResolve = false

        override fun resolve(caller: ToolCaller, descriptor: ToolDescriptor, arguments: JsonValue): ToolBinding? {
            if (throwOnResolve) throw IllegalArgumentException("resolver failure")
            return binding
        }
    }

    private class TestGate : ToolExecutionGate {
        val approvals = mutableListOf<ToolApproval>()
        var allow = true
        var cancel = false
        var parallel = false
        var action: () -> Unit = {}

        override val parallelSafe: Boolean get() = parallel

        override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult {
            approvals += approval
            action()
            if (cancel) throw CancellationException("test cancellation")
            if (!allow) return ToolDispatchResult.Failure("DENIED_BY_TEST")
            return run()
        }
    }
}
