package com.deepstudent.services.script.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.script.api.ScriptLimits
import java.time.Duration

/** Translates only the frozen PTC command fields; the engine's other limits are host-owned. */
object S321PtcRequest {
    fun parse(payload: JsonValue, parent: ScriptLimits? = null): ScriptTaskRequest {
        val arguments = payload as? JsonValue.Object ?: invalid("ptc_run arguments must be an object")
        if (arguments.keys().any { it !in fields }) invalid("ptc_run arguments contain an unsupported field")
        val ceiling = parent ?: ScriptLimits()
        val source = source(arguments, ceiling.maxSourceBytes)
        val calls = budget(arguments["max_calls"], "max_calls", ScriptLimits.DEFAULT_MAX_TOOL_CALLS, ScriptLimits.MAX_TOOL_CALLS)
        val seconds = budget(arguments["timeout_secs"], "timeout_secs", defaultSeconds, maxSeconds)
        val wallTime = minOf(Duration.ofSeconds(seconds.toLong()), parent?.wallTime ?: ScriptLimits.MAX_WALL_TIME)
        if (wallTime.toMillis() == 0L) invalid("ptc_run has less than one millisecond of wall budget")
        return ScriptTaskRequest(
            source,
            ceiling.copy(
                maxToolCalls = minOf(calls, parent?.maxToolCalls ?: ScriptLimits.MAX_TOOL_CALLS),
                wallTime = wallTime,
                maxEngineTicks = minOf(ceiling.maxEngineTicks, ScriptLimits.DEFAULT_MAX_ENGINE_TICKS),
            ),
        )
    }

    private fun source(arguments: JsonValue.Object, maxBytes: Int): String {
        val script = (arguments["script"] as? JsonValue.Text)?.value ?: invalid("ptc_run requires a script string")
        if (script.length > maxBytes || script.toByteArray(Charsets.UTF_8).size > maxBytes) invalid("ptc_run script is too large")
        if (script.isBlank()) invalid("ptc_run script cannot be blank")
        return script
    }

    private fun budget(value: JsonValue?, name: String, default: Int, maximum: Int): Int {
        if (value == null) return default
        val number = (value as? JsonValue.Number)?.literal?.toBigDecimalOrNull()
            ?: invalid("ptc_run $name must be a non-negative integer")
        if (number.signum() < 0 || (number.scale() > 0 && number.stripTrailingZeros().scale() > 0)) {
            invalid("ptc_run $name must be a non-negative integer")
        }
        if (number.signum() == 0) return default
        return number.min(maximum.toBigDecimal()).toInt()
    }

    private fun invalid(message: String): Nothing = throw ScriptRequestException("INVALID_PTC_REQUEST", message)

    private val fields = setOf("script", "max_calls", "timeout_secs")
    private val defaultSeconds = ScriptLimits.DEFAULT_WALL_TIME.seconds.toInt()
    private val maxSeconds = ScriptLimits.MAX_WALL_TIME.seconds.toInt()
}
