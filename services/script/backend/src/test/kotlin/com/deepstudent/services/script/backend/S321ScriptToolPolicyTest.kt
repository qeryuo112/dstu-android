package com.deepstudent.services.script.backend

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.time.MonotonicClock
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.api.ScriptToolPort
import com.deepstudent.services.script.api.ScriptToolResult
import org.junit.Assert.assertEquals
import org.junit.Test

class S321ScriptToolPolicyTest {
    @Test
    fun onlyExactRegisteredNamesCanReachAuthorizationOrDispatch() {
        val fixture = Fixture()
        try {
            for (name in listOf("synthetic-unsupported", "script_add", " builtin-script_add", "builtin-ptc_run")) {
                val result = fixture.broker.call(name, JsonValue.Object.EMPTY)
                assertEquals(name, ScriptFailureKind.POLICY_VIOLATION, (result as? ScriptToolResult.Fatal)?.kind)
            }
            assertEquals(0, fixture.authorized)
            assertEquals(0, fixture.invoked)
            assertEquals(0, fixture.broker.callsUsed)
            assertEquals(emptyList<ScriptTraceEntry>(), fixture.broker.trace)
        } finally {
            fixture.broker.close()
        }
    }

    @Test
    fun deadlineDoesNotAuthorizeOrInvokeEvenAnAllowedName() {
        val fixture = Fixture(deadlineNanos = 100)
        try {
            val result = fixture.broker.call("builtin-script_add", JsonValue.Object.EMPTY)
            assertEquals(ScriptFailureKind.WALL_TIME, (result as? ScriptToolResult.Fatal)?.kind)
            assertEquals(0, fixture.authorized)
            assertEquals(0, fixture.invoked)
            assertEquals(0, fixture.broker.callsUsed)
        } finally {
            fixture.broker.close()
        }
    }

    @Test
    fun refusedApprovalIsFatalRatherThanAScriptReadableSuccessPath() {
        val fixture = Fixture(toolResult = ScriptToolResult.Failure("DENIED", "tool call failed"))
        try {
            val result = fixture.broker.call("builtin-script_add", JsonValue.Object.EMPTY)
            assertEquals(ScriptFailureKind.POLICY_VIOLATION, (result as? ScriptToolResult.Fatal)?.kind)
            assertEquals(1, fixture.authorized)
            assertEquals(1, fixture.invoked)
            assertEquals("DENIED: tool call failed", fixture.broker.trace.single().error)
        } finally {
            fixture.broker.close()
        }
    }

    private class Fixture(deadlineNanos: Long = Long.MAX_VALUE, toolResult: ScriptToolResult = ScriptToolResult.Success(JsonValue.Null)) {
        var authorized = 0
        var invoked = 0
        private val authorizer = ScriptToolAuthorizer {
            authorized++
            ScriptAuthorization.Allowed
        }
        val broker = ScriptToolBroker(
            TaskId.parse("s321-policy"),
            1,
            1,
            ScriptToolPolicy.strict(setOf("builtin-script_add"), authorizer, registered = { it == "builtin-script_add" }),
            ScriptToolPort { _, _ ->
                invoked++
                toolResult
            },
            MonotonicClock { 100 },
            ScriptCallControl(deadlineNanos),
        )
    }
}
