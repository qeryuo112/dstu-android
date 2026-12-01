package com.deepstudent.services.tools.backend

import com.deepstudent.core.common.json.JsonValue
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ToolDispatchLimitsTest {
    private val calls = AtomicInteger()

    @Test fun wideArrayExceedsNodeBudgetBeforeAnyCanonicalWork() {
        val wide = JsonValue.array((0 until 4_097).map { JsonValue.integer(it.toLong()) })
        val fixture = fixture()
        assertEquals(
            ToolDispatchCodes.ARGUMENTS_TOO_COMPLEX,
            rejected(fixture.dispatcher.prepare(fixture.session, invocation(wide))),
        )
        assertTrue(fixture.gate.approvals.isEmpty())
        assertEquals(0, calls.get())
    }

    @Test fun controlCharacterTextHitsEscapeExpandedUpperBound() {
        val escaped = JsonValue.text("\u0001".repeat(65_000))
        val fixture = fixture()
        assertEquals(
            ToolDispatchCodes.ARGUMENTS_TOO_LARGE,
            rejected(fixture.dispatcher.prepare(fixture.session, invocation(escaped))),
        )
        assertTrue(fixture.gate.approvals.isEmpty())
        assertEquals(0, calls.get())
    }

    @Test fun largeIntegerLiteralIsAcceptedAndNotTruncated() = runBlocking {
        val literal = "123456789012345678901234567890"
        val arguments = JsonValue.obj("n" to JsonValue.Number.raw(literal))
        val fixture = fixture(echo = true)
        val prepared = (fixture.dispatcher.prepare(fixture.session, invocation(arguments)) as ToolPreparation.Ready).call
        val result = fixture.dispatcher.execute(prepared)
        assertEquals(ToolDispatchResult.Success(arguments, false), result)
        assertEquals(literal, ((result as ToolDispatchResult.Success).output as JsonValue.Object)["n"].toString())
    }

    @Test fun outputPreflightUsesTheBoundByteBudget() = runBlocking {
        val text = "粤𠮷".repeat(149_795)
        val exact = JsonValue.obj("text" to JsonValue.text(text))
        assertEquals(1_048_576, exact.canonical().toByteArray(Charsets.UTF_8).size)
        val exactCalls = AtomicInteger()
        val exactHandler = ToolHandler { _ ->
            exactCalls.incrementAndGet()
            ToolHandlerResult.Success(exact)
        }
        val exactFixture = fixture(echo = true, outputBytes = 1_048_576, handlerOverride = exactHandler)
        val prepared = exactFixture.dispatcher.prepare(exactFixture.session, echoInvocation(JsonValue.Object.EMPTY))
        val result = exactFixture.dispatcher.execute((prepared as ToolPreparation.Ready).call)
        assertEquals(1, exactCalls.get())
        assertTrue("exact-size output must pass", result is ToolDispatchResult.Success)
        assertTrue(
            "external flag must stay false",
            !(result as ToolDispatchResult.Success).external,
        )
        assertTrue("exact output must be returned unchanged", result.output === exact)

        val underCalls = AtomicInteger()
        val underHandler = ToolHandler { _ ->
            underCalls.incrementAndGet()
            ToolHandlerResult.Success(exact)
        }
        val underFixture = fixture(echo = true, outputBytes = 1_048_575, handlerOverride = underHandler)
        val underPrepared = underFixture.dispatcher.prepare(underFixture.session, echoInvocation(JsonValue.Object.EMPTY))
        val underResult = underFixture.dispatcher.execute((underPrepared as ToolPreparation.Ready).call)
        assertEquals(1, underCalls.get())
        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.OUTPUT_TOO_LARGE), underResult)

        val overCalls = AtomicInteger()
        val overHandler = ToolHandler { _ ->
            overCalls.incrementAndGet()
            ToolHandlerResult.Success(JsonValue.obj("text" to JsonValue.text(text + "a")))
        }
        val overFixture = fixture(echo = true, outputBytes = 1_048_576, handlerOverride = overHandler)
        val overPrepared = overFixture.dispatcher.prepare(overFixture.session, echoInvocation(JsonValue.Object.EMPTY))
        val overResult = overFixture.dispatcher.execute((overPrepared as ToolPreparation.Ready).call)
        assertEquals(1, overCalls.get())
        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.OUTPUT_TOO_LARGE), overResult)
    }

    @Test fun inputAndPostEscapeHardLimitsStayTight() = runBlocking {
        val tooWide = JsonValue.obj("text" to JsonValue.text("a".repeat(65_537)))
        val inputFixture = fixture(echo = true, outputBytes = 1_048_576)
        assertEquals(
            ToolDispatchCodes.ARGUMENTS_TOO_LARGE,
            rejected(inputFixture.dispatcher.prepare(inputFixture.session, echoInvocation(tooWide))),
        )
        assertTrue(inputFixture.gate.approvals.isEmpty())
        assertEquals(0, calls.get())

        val escapeCalls = AtomicInteger()
        val escaped = JsonValue.text("\u0001".repeat(12))
        val escapeHandler = ToolHandler { _ ->
            escapeCalls.incrementAndGet()
            ToolHandlerResult.Success(escaped)
        }
        val escapeFixture = fixture(echo = true, outputBytes = 64, handlerOverride = escapeHandler)
        val prepared = escapeFixture.dispatcher.prepare(escapeFixture.session, echoInvocation(JsonValue.Object.EMPTY))
        val result = escapeFixture.dispatcher.execute((prepared as ToolPreparation.Ready).call)
        assertEquals(1, escapeCalls.get())
        assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.OUTPUT_TOO_LARGE), result)
    }

    private fun fixture(echo: Boolean = false, outputBytes: Int = 65_536, handlerOverride: ToolHandler? = null): Fixture {
        val descriptor = if (echo) echoDescriptor() else sumDescriptor()
        val handler = handlerOverride ?: if (echo) {
            ToolHandler { arguments -> ToolHandlerResult.Success(arguments) }
        } else {
            ToolHandler { arguments ->
                calls.incrementAndGet()
                ToolHandlerResult.Success(arguments)
            }
        }
        val registry = ToolRegistry()
        registry.register(descriptor, handler)
        val resolver = StaticResolver(ToolBinding(ToolTarget.APP, 4242, null, 5_000, outputBytes))
        return Fixture(ToolDispatcher(registry, resolver), TestGate())
    }

    private fun sumDescriptor() = descriptor("test_sum", ToolSchema.signedIntegerPair("a", "b"))

    private fun echoDescriptor() = descriptor("test_echo", ToolSchema.unrestricted())

    private fun descriptor(name: String, schema: ToolSchema) = ToolDescriptor(
        name = name,
        owner = "script",
        version = 1,
        description = "test tool",
        input = schema,
        policy = ToolPolicy("test.capability", setOf(ToolTarget.APP), ToolAccess.NONE, ToolSensitivity.LOW, ToolProvenance.LOCAL),
    )

    private fun invocation(arguments: JsonValue) = ToolInvocation(
        "call-1",
        if (arguments is JsonValue.Object &&
            arguments.containsKey("n")
        ) {
            "test_echo"
        } else {
            "test_sum"
        },
        arguments,
    )

    private fun echoInvocation(arguments: JsonValue) = ToolInvocation("call-1", "test_echo", arguments)

    private fun rejected(preparation: ToolPreparation) = (preparation as ToolPreparation.Rejected).code

    private class Fixture(val dispatcher: ToolDispatcher, val gate: TestGate) {
        val session = ToolSession(ToolCaller(ToolOrigin.CHAT, "principal-1"), gate, ToolTurnState())
    }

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
}
