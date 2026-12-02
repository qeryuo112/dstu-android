package com.deepstudent.services.script.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.script.api.ScriptLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Duration

class S321PtcRequestTest {
    @Test
    fun frozenDefaultsAndCeilingsMapToEngineLimits() {
        val defaults = parseRequest(payload()).limits
        assertEquals(50, defaults.maxToolCalls)
        assertEquals(Duration.ofSeconds(120), defaults.wallTime)
        assertEquals(defaults, parseRequest(payload(JsonValue.integer(0), JsonValue.integer(0))).limits)

        val clamped = parseRequest(payload(JsonValue.Number.raw("999999999999999999999"), JsonValue.integer(601))).limits
        assertEquals(200, clamped.maxToolCalls)
        assertEquals(Duration.ofSeconds(600), clamped.wallTime)
    }

    @Test
    fun trustedParentCanOnlyLowerTheRequestedAndEngineBudgets() {
        val parent = ScriptLimits(
            maxSourceBytes = 512,
            maxToolCalls = 2,
            wallTime = Duration.ofMillis(750),
            maxMemoryBytes = ScriptLimits.MIN_MEMORY_BYTES,
            maxStackBytes = ScriptLimits.MIN_STACK_BYTES,
            maxEngineTicks = 20,
            maxResultBytes = 900,
        )
        val limits = parseRequest(payload(JsonValue.Number.raw("1.0"), JsonValue.integer(3)), parent).limits
        assertEquals(parent.copy(maxToolCalls = 1), limits)
        assertEquals(parent, parseRequest(payload(), parent).limits)
    }

    @Test
    fun invalidTypesModesAndSourcesAreRejectedBeforeExecution() {
        val invalid = listOf(
            JsonValue.Null,
            JsonValue.obj("script" to JsonValue.text("  ")),
            JsonValue.obj("script" to JsonValue.integer(3)),
            JsonValue.obj("script" to JsonValue.text("文".repeat(22_000))),
            JsonValue.obj("script" to JsonValue.text("1 + 2"), "mode" to JsonValue.text("call")),
            payload(JsonValue.text("1")),
            payload(JsonValue.integer(-1)),
            payload(JsonValue.Number.raw("1.5")),
            payload(seconds = JsonValue.Null),
        )
        for (request in invalid) {
            assertEquals("INVALID_PTC_REQUEST", assertThrows(ScriptRequestException::class.java) { parseRequest(request) }.code)
        }
        val parent = ScriptLimits(maxSourceBytes = 4)
        assertEquals(
            "INVALID_PTC_REQUEST",
            assertThrows(ScriptRequestException::class.java) { parseRequest(payload(), parent) }.code,
        )
    }

    private fun payload(calls: JsonValue? = null, seconds: JsonValue? = null): JsonValue = JsonValue.Object.Builder()
        .put("script", "1 + 2")
        .putIfNotNull("max_calls", calls)
        .putIfNotNull("timeout_secs", seconds)
        .build()

    private fun parseRequest(payload: JsonValue, parent: ScriptLimits? = null): ScriptTaskRequest = S321PtcRequest.parse(payload, parent)
}
