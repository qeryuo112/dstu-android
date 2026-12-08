package com.deepstudent.features.workflow.data.codec

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowValue

internal object WorkflowExtractionCodec {
    fun encode(operation: WorkflowExtraction): JsonValue.Object = when (operation) {
        is WorkflowExtraction.Regex -> encodeRegex(operation)
        is WorkflowExtraction.Json -> encodeJson(operation)
        is WorkflowExtraction.Substring -> encodeSubstring(operation)
        is WorkflowExtraction.Concat -> encodeConcat(operation)
        is WorkflowExtraction.RandomInt -> encodeRandomInt(operation)
        is WorkflowExtraction.RandomString -> encodeRandomString(operation)
    }

    private fun encodeRegex(operation: WorkflowExtraction.Regex): JsonValue.Object = JsonValue.obj(
        "type" to JsonValue.text("regex"),
        "source" to WorkflowValueCodec.encode(operation.source),
        "pattern" to JsonValue.text(operation.pattern),
        "group" to JsonValue.integer(operation.group.toLong()),
        "default" to JsonValue.text(operation.defaultValue),
    )

    private fun encodeJson(operation: WorkflowExtraction.Json): JsonValue.Object = JsonValue.obj(
        "type" to JsonValue.text("json"),
        "source" to WorkflowValueCodec.encode(operation.source),
        "path" to JsonValue.text(operation.path),
        "default" to JsonValue.text(operation.defaultValue),
    )

    private fun encodeSubstring(operation: WorkflowExtraction.Substring): JsonValue.Object = JsonValue.obj(
        "type" to JsonValue.text("substring"),
        "source" to WorkflowValueCodec.encode(operation.source),
        "start" to JsonValue.integer(operation.start.toLong()),
        "length" to JsonValue.integer(operation.length.toLong()),
        "default" to JsonValue.text(operation.defaultValue),
    )

    private fun encodeConcat(operation: WorkflowExtraction.Concat): JsonValue.Object = JsonValue.obj(
        "type" to JsonValue.text("concat"),
        "values" to JsonValue.array(operation.values.map(WorkflowValueCodec::encode)),
    )

    private fun encodeRandomInt(operation: WorkflowExtraction.RandomInt): JsonValue.Object = JsonValue.obj(
        "type" to JsonValue.text("random_int"),
        "min" to JsonValue.integer(operation.min.toLong()),
        "max" to JsonValue.integer(operation.max.toLong()),
        "fixed" to (operation.fixed?.let { JsonValue.integer(it.toLong()) } ?: JsonValue.Null),
    )

    private fun encodeRandomString(operation: WorkflowExtraction.RandomString): JsonValue.Object = JsonValue.obj(
        "type" to JsonValue.text("random_string"),
        "length" to JsonValue.integer(operation.length.toLong()),
        "charset" to JsonValue.text(operation.charset),
        "fixed" to (operation.fixed?.let(JsonValue::text) ?: JsonValue.Null),
    )

    fun decode(value: JsonValue.Object, path: String): WorkflowExtraction =
        when (val type = JsonFields.string(value, "type", "$path.type")) {
            "regex" -> regex(value, path)
            "json" -> json(value, path)
            "substring" -> substring(value, path)
            "concat" -> concat(value, path)
            "random_int" -> randomInt(value, path)
            "random_string" -> randomString(value, path)
            else -> JsonFields.fieldError("$path.type", "must be a known extraction type")
        }

    private fun regex(value: JsonValue.Object, path: String): WorkflowExtraction = WorkflowExtraction.Regex(
        source(value, path),
        JsonFields.string(value, "pattern", "$path.pattern"),
        WorkflowCodecSupport.intValue(value, "group", "$path.group"),
        JsonFields.string(value, "default", "$path.default"),
    )

    private fun json(value: JsonValue.Object, path: String): WorkflowExtraction = WorkflowExtraction.Json(
        source(value, path),
        JsonFields.string(value, "path", "$path.path"),
        JsonFields.string(value, "default", "$path.default"),
    )

    private fun substring(value: JsonValue.Object, path: String): WorkflowExtraction = WorkflowExtraction.Substring(
        source(value, path),
        WorkflowCodecSupport.intValue(value, "start", "$path.start"),
        WorkflowCodecSupport.intValue(value, "length", "$path.length"),
        JsonFields.string(value, "default", "$path.default"),
    )

    private fun concat(value: JsonValue.Object, path: String): WorkflowExtraction = WorkflowExtraction.Concat(
        java.util.Collections.unmodifiableList(
            WorkflowCodecSupport.requiredArray(value, "values", "$path.values").mapIndexed { index, item ->
                WorkflowValueCodec.decode(asObject(item, "$path.values[$index]"), "$path.values[$index]")
            },
        ),
    )

    private fun randomInt(value: JsonValue.Object, path: String): WorkflowExtraction = WorkflowExtraction.RandomInt(
        WorkflowCodecSupport.intValue(value, "min", "$path.min"),
        WorkflowCodecSupport.intValue(value, "max", "$path.max"),
        WorkflowCodecSupport.optionalIntValue(value, "fixed", "$path.fixed"),
    )

    private fun randomString(value: JsonValue.Object, path: String): WorkflowExtraction = WorkflowExtraction.RandomString(
        WorkflowCodecSupport.intValue(value, "length", "$path.length"),
        JsonFields.string(value, "charset", "$path.charset"),
        JsonFields.optionalString(value, "fixed", "$path.fixed"),
    )

    private fun source(value: JsonValue.Object, path: String): WorkflowValue =
        WorkflowValueCodec.decode(asObject(value["source"], "$path.source"), "$path.source")

    private fun asObject(value: JsonValue?, path: String): JsonValue.Object =
        value as? JsonValue.Object ?: JsonFields.fieldError(path, "must be an object")
}
