package com.deepstudent.services.tools.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.tools.api.PreparedToolCall
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolApproval
import com.deepstudent.services.tools.api.ToolBinding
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolScopedDispatchTest {
    private val registry = ToolRegistry()
    private val dispatcher = ToolDispatcher(registry, { _, _, _ -> null })
    private val descriptor = ToolDescriptor(
        "test_scoped",
        "test",
        1,
        "Synthetic proposal tool",
        ToolSchema.unrestricted(),
        ToolPolicy("test.proposal", setOf(ToolTarget.APP), ToolAccess.WRITE, ToolSensitivity.MEDIUM, ToolProvenance.LOCAL),
    )

    @Test
    fun sameNameUsesOnlyTheExactSessionsTrustedBindingAndHandler() = runBlocking {
        val gate = RecordingGate()
        val a = session(gate = gate)
        val b = session(gate = gate) // Same principal as an independent variant, not an identity key.
        val first = tool("first")
        val second = tool("second")
        registry.registerScoped(a, listOf(first)).use {
            registry.registerScoped(b, listOf(second)).use {
                assertEquals(ToolDispatchResult.Success(JsonValue.text("first"), false), dispatcher.execute(prepare(a)))
                assertEquals(ToolDispatchResult.Success(JsonValue.text("second"), false), dispatcher.execute(prepare(b)))
            }
        }
        assertEquals(listOf(first.binding, second.binding), gate.approvals.map { it.binding })
    }

    @Test
    fun catalogAndOtherSessionsCannotFindScopedEntriesOrReachApproval() {
        val gate = RecordingGate()
        val authorized = session(gate = gate)
        val global = ToolDescriptor("test_global", descriptor.owner, 1, "Global", descriptor.input, descriptor.policy)
        registry.register(global, tool("global").handler)
        registry.registerScoped(authorized, listOf(tool("authorized"))).use {
            assertNull(registry.lookup(descriptor.name))
            assertEquals(listOf(global), registry.snapshot())
            assertEquals(global, registry.lookup(global.name))
            val callers = listOf(
                session(gate = gate),
                session(gate = gate, principal = "other"),
                session(ToolOrigin.SCRIPT, gate),
                session(ToolOrigin.PLUGIN, gate),
            )
            callers.forEach {
                assertEquals(ToolPreparation.Rejected(ToolDispatchCodes.TOOL_NOT_FOUND), dispatcher.prepare(it, invocation()))
            }
            assertTrue(gate.approvals.isEmpty())
        }
    }

    @Test
    fun closingScopeWhileApprovalIsPendingMakesPreparedEntryStale() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val allow = CompletableDeferred<Unit>()
        val gate = RecordingGate {
            waiting.complete(Unit)
            allow.await()
        }
        val session = session(gate = gate)
        val tool = ToolRegistry.ScopedTool(descriptor, ToolHandler { error("revoked handler executed") }, tool("old").binding)
        registry.registerScoped(session, listOf(tool)).use { registration ->
            val prepared = prepare(session)
            val work = async { dispatcher.execute(prepared) }
            withTimeout(5_000) { waiting.await() }
            registration.close()
            assertEquals(ToolPreparation.Rejected(ToolDispatchCodes.TOOL_NOT_FOUND), dispatcher.prepare(session, invocation()))
            registry.registerScoped(session, listOf(tool("new"))).use {
                allow.complete(Unit)
                assertEquals(ToolDispatchResult.Failure(ToolDispatchCodes.STALE_ENTRY), withTimeout(5_000) { work.await() })
            }
        }
        assertEquals(listOf(tool.binding), gate.approvals.map { it.binding })
    }

    @Test
    fun duplicateAndGlobalNameCollisionsAreRejectedInBothDirections() {
        val session = session()
        val tool = tool("scoped")
        assertThrows(IllegalArgumentException::class.java) { registry.registerScoped(session, listOf(tool, tool)) }
        registry.registerScoped(session, listOf(tool)).use {
            assertThrows(IllegalArgumentException::class.java) { registry.register(descriptor, tool.handler) }
            assertThrows(IllegalArgumentException::class.java) { registry.registerScoped(session, listOf(tool)) }
        }
        registry.register(descriptor, tool.handler)
        assertThrows(IllegalArgumentException::class.java) { registry.registerScoped(session, listOf(tool)) }
    }

    @Test
    fun onlyChatSessionsCanRegisterScopedTools() {
        val tool = tool("scoped")
        for (origin in listOf(ToolOrigin.SCRIPT, ToolOrigin.PLUGIN)) {
            assertThrows(IllegalArgumentException::class.java) { registry.registerScoped(session(origin), listOf(tool)) }
        }
    }

    @Test
    fun textObjectSchemaEnforcesRequiredTypesLengthsAndNoUnknownFields() {
        val schema = ToolSchema.requiredTextObject(linkedMapOf("relativePath" to 1..4, "content" to 0..3))
        assertEquals(JsonValue.bool(false), schema.json["additionalProperties"])
        assertEquals(JsonValue.array(listOf(JsonValue.text("relativePath"), JsonValue.text("content"))), schema.json["required"])
        assertTrue(schema.accepts(JsonValue.parse("""{"relativePath":"a","content":"中文🙂"}""")))
        assertTrue(schema.accepts(JsonValue.parse("""{"relativePath":"a","content":""}""")))
        for (invalid in listOf(
            """{"relativePath":"a"}""",
            """{"relativePath":"a","content":1}""",
            """{"relativePath":"a","content":null}""",
            """{"relativePath":"a","content":"","owner":"other"}""",
            """{"relativePath":"","content":""}""",
            """{"relativePath":"abcde","content":""}""",
            """{"relativePath":"a","content":"中文🙂a"}""",
        )) {
            assertFalse(invalid, schema.accepts(JsonValue.parse(invalid)))
        }
    }

    private fun tool(label: String) = ToolRegistry.ScopedTool(
        descriptor,
        ToolHandler { ToolHandlerResult.Success(JsonValue.text(label)) },
        ToolBinding(ToolTarget.APP, 4242, "root.$label", 1_000, 512),
    )

    private fun session(origin: ToolOrigin = ToolOrigin.CHAT, gate: RecordingGate = RecordingGate(), principal: String = "chat-test") =
        ToolSession(ToolCaller(origin, principal), gate, ToolTurnState())

    private fun invocation() = ToolInvocation("call-1", descriptor.name, JsonValue.Object.EMPTY)

    private fun prepare(session: ToolSession): PreparedToolCall {
        val result = dispatcher.prepare(session, invocation())
        assertTrue("exact registered session must prepare, got $result", result is ToolPreparation.Ready)
        return (result as ToolPreparation.Ready).call
    }

    private class RecordingGate(private val before: suspend () -> Unit = {}) : ToolExecutionGate {
        val approvals = mutableListOf<ToolApproval>()

        override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult {
            approvals += approval
            before()
            return run()
        }
    }
}
