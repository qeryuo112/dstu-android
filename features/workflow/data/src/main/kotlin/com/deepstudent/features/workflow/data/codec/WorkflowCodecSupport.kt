package com.deepstudent.features.workflow.data.codec

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue

internal object WorkflowCodecSupport {
    fun requiredArray(value: JsonValue.Object, key: String, path: String): List<JsonValue> {
        val field = value[key] ?: JsonFields.fieldError(path, "is required")
        return (field as? JsonValue.Array)?.values ?: JsonFields.fieldError(path, "must be an array")
    }

    fun intValue(value: JsonValue.Object, key: String, path: String): Int = intRange(JsonFields.integer(value, key, path), path)

    fun optionalIntValue(value: JsonValue.Object, key: String, path: String): Int? =
        JsonFields.optionalInteger(value, key, path)?.let { intRange(it, path) }

    fun intRange(value: Long, path: String): Int {
        if (value < Int.MIN_VALUE.toLong() || value > Int.MAX_VALUE.toLong()) {
            JsonFields.fieldError(path, "must fit in an integer")
        }
        return value.toInt()
    }

    fun <T : Enum<T>> enumValue(entries: List<T>, name: String, path: String): T =
        entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: JsonFields.fieldError(path, "must be a known value")

    fun enumName(value: Enum<*>): String = value.name.lowercase()
}
