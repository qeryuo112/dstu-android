package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.number.Int64Bounds
import com.deepstudent.services.script.api.ScriptLimits
import com.deepstudent.services.script.backend.S321PtcRequest
import com.deepstudent.services.script.backend.ScriptRequestException
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget

internal object MainPtcToolArguments {
    private const val MAX_PAGE_BYTES = 1_024
    private const val HANDLE_ID_PREFIX = "ptc-result:"
    private val sha256 = Regex("[a-f0-9]{64}")
    private val handleSchema = ToolSchema.closedObject(
        mapOf(
            "id" to stringProperty(HANDLE_ID_PREFIX.length + 64, "^ptc-result:[a-f0-9]{64}$"),
            "sha256" to stringProperty(64, "^[a-f0-9]{64}$"),
            "size_bytes" to integerProperty(1, ScriptLimits.DEFAULT_MAX_RESULT_BYTES.toLong()),
        ),
        setOf("id", "sha256", "size_bytes"),
        ::validHandle,
    )

    val run = descriptor(
        "builtin-ptc_run",
        "Run a bounded pure script using independently approved ADD and ECHO",
        ToolAccess.NONE,
        ToolSchema.closedObject(
            mapOf(
                "script" to JsonValue.Object.Builder().put("type", "string").put("minLength", 1)
                    .put("maxLength", ScriptLimits.DEFAULT_MAX_SOURCE_BYTES).build(),
                "max_calls" to integerProperty(0),
                "timeout_secs" to integerProperty(0),
            ),
            setOf("script"),
            ::validRun,
        ),
    )

    val read = descriptor(
        "builtin-ptc_object_read",
        "Read a bounded UTF-8 page from a PTC object returned in this variant",
        ToolAccess.READ,
        ToolSchema.closedObject(
            mapOf(
                "object_handle" to handleSchema.json,
                "offset" to integerProperty(0, Int64Bounds.JSON_SAFE_MAX),
                "limit" to integerProperty(1, MAX_PAGE_BYTES.toLong()),
            ),
            setOf("object_handle"),
        ) { decodePage(it) != null },
    )

    data class Page(val handle: JsonValue.Object, val offset: Long, val limit: Int)

    fun decodePage(arguments: JsonValue.Object): Page? {
        val handle = arguments["object_handle"] as? JsonValue.Object ?: return null
        if (!handleSchema.accepts(handle)) return null
        val offset = arguments.integerOrDefault("offset", 0) ?: return null
        val limit = arguments.integerOrDefault("limit", MAX_PAGE_BYTES.toLong()) ?: return null
        return Page(handle, offset, limit.toInt()).takeIf { offset in 0..Int64Bounds.JSON_SAFE_MAX && limit in 1..MAX_PAGE_BYTES.toLong() }
    }

    private fun validRun(arguments: JsonValue.Object): Boolean = try {
        S321PtcRequest.parse(arguments)
        true
    } catch (_: ScriptRequestException) {
        false
    }

    private fun validHandle(handle: JsonValue.Object): Boolean {
        val hash = (handle["sha256"] as? JsonValue.Text)?.value ?: return false
        val size = (handle["size_bytes"] as? JsonValue.Number)?.asLongOrNull() ?: return false
        return sha256.matches(hash) && handle["id"] == JsonValue.text(HANDLE_ID_PREFIX + hash) &&
            size in 1..ScriptLimits.DEFAULT_MAX_RESULT_BYTES.toLong()
    }

    private fun JsonValue.Object.integerOrDefault(key: String, default: Long): Long? = when (val value = this[key]) {
        null -> default
        is JsonValue.Number -> value.asLongOrNull()
        else -> null
    }

    private fun integerProperty(min: Long, max: Long? = null) = JsonValue.Object.Builder().put("type", "integer").put("minimum", min)
        .apply { max?.let { put("maximum", it) } }.build()

    private fun stringProperty(length: Int, pattern: String) = JsonValue.Object.Builder().put("type", "string").put("minLength", length)
        .put("maxLength", length).put("pattern", pattern).build()

    private fun descriptor(name: String, description: String, access: ToolAccess, schema: ToolSchema) = ToolDescriptor(
        name,
        "ptc",
        1,
        description,
        schema,
        ToolPolicy("script.ptc", setOf(ToolTarget.APP), access, ToolSensitivity.MEDIUM, ToolProvenance.LOCAL),
    )
}
