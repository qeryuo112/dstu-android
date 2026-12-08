package com.deepstudent.features.workflow.data.codec

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowValue

internal object WorkflowValueCodec {
    fun encode(value: WorkflowValue): JsonValue.Object = when (value) {
        is WorkflowValue.Literal -> JsonValue.obj("literal" to value.value)
        is WorkflowValue.NodeOutput -> JsonValue.obj("ref" to JsonValue.text(value.nodeId))
    }

    fun decode(value: JsonValue.Object, path: String): WorkflowValue {
        val keys = value.keys()
        if (keys.size != 1) JsonFields.fieldError(path, "must hold exactly one value form")
        return when (keys.single()) {
            "literal" -> WorkflowValue.Literal(value["literal"] ?: JsonValue.Null)
            "ref" -> WorkflowValue.NodeOutput(JsonFields.string(value, "ref", "$path.ref"))
            else -> JsonFields.fieldError(path, "must be a literal or ref value")
        }
    }
}
