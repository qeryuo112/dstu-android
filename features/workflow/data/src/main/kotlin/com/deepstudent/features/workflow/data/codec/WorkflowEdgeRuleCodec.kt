package com.deepstudent.features.workflow.data.codec

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowEdgeRule

internal object WorkflowEdgeRuleCodec {
    fun encode(rule: WorkflowEdgeRule): JsonValue.Object = when (rule) {
        WorkflowEdgeRule.Default -> JsonValue.obj("type" to JsonValue.text("default"))

        WorkflowEdgeRule.OnSuccess -> JsonValue.obj("type" to JsonValue.text("on_success"))

        WorkflowEdgeRule.OnError -> JsonValue.obj("type" to JsonValue.text("on_error"))

        is WorkflowEdgeRule.BooleanResult -> JsonValue.obj(
            "type" to JsonValue.text("boolean"),
            "expected" to JsonValue.bool(rule.expected),
        )

        is WorkflowEdgeRule.TextMatch -> JsonValue.obj(
            "type" to JsonValue.text("text_match"),
            "pattern" to JsonValue.text(rule.pattern),
        )
    }

    fun decode(value: JsonValue.Object, path: String): WorkflowEdgeRule = when (val type = JsonFields.string(value, "type", "$path.type")) {
        "default" -> WorkflowEdgeRule.Default
        "on_success" -> WorkflowEdgeRule.OnSuccess
        "on_error" -> WorkflowEdgeRule.OnError
        "boolean" -> WorkflowEdgeRule.BooleanResult(JsonFields.boolean(value, "expected", "$path.expected"))
        "text_match" -> WorkflowEdgeRule.TextMatch(JsonFields.string(value, "pattern", "$path.pattern"))
        else -> JsonFields.fieldError("$path.type", "must be a known rule type")
    }
}
