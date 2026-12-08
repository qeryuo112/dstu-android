package com.deepstudent.features.workflow.data.codec

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowComparison
import com.deepstudent.features.workflow.api.WorkflowLogic
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue

internal object WorkflowActionCodec {
    fun encode(action: WorkflowAction): JsonValue.Object = when (action) {
        is WorkflowAction.Trigger -> JsonValue.obj(
            "type" to JsonValue.text("trigger"),
            "kind" to JsonValue.text(WorkflowCodecSupport.enumName(action.kind)),
        )

        is WorkflowAction.Tool -> JsonValue.obj(
            "type" to JsonValue.text("tool"),
            "name" to JsonValue.text(action.name),
            "arguments" to encodeArguments(action.arguments),
        )

        is WorkflowAction.Agent -> JsonValue.obj(
            "type" to JsonValue.text("agent"),
            "prompt" to WorkflowValueCodec.encode(action.prompt),
        )

        is WorkflowAction.Condition -> JsonValue.obj(
            "type" to JsonValue.text("condition"),
            "left" to WorkflowValueCodec.encode(action.left),
            "operator" to JsonValue.text(WorkflowCodecSupport.enumName(action.operator)),
            "right" to WorkflowValueCodec.encode(action.right),
        )

        is WorkflowAction.Logic -> JsonValue.obj(
            "type" to JsonValue.text("logic"),
            "operator" to JsonValue.text(WorkflowCodecSupport.enumName(action.operator)),
        )

        is WorkflowAction.Extract -> JsonValue.obj(
            "type" to JsonValue.text("extract"),
            "operation" to WorkflowExtractionCodec.encode(action.operation),
        )
    }

    fun decode(value: JsonValue.Object, path: String): WorkflowAction = when (val type = JsonFields.string(value, "type", "$path.type")) {
        "trigger" -> WorkflowAction.Trigger(
            WorkflowCodecSupport.enumValue(WorkflowTrigger.entries, JsonFields.string(value, "kind", "$path.kind"), "$path.kind"),
        )

        "tool" -> WorkflowAction.Tool(
            JsonFields.string(value, "name", "$path.name"),
            decodeArguments(value, path),
        )

        "agent" -> WorkflowAction.Agent(
            WorkflowValueCodec.decode(asObject(value["prompt"], "$path.prompt"), "$path.prompt"),
        )

        "condition" -> WorkflowAction.Condition(
            WorkflowValueCodec.decode(asObject(value["left"], "$path.left"), "$path.left"),
            WorkflowCodecSupport.enumValue(
                WorkflowComparison.entries,
                JsonFields.string(value, "operator", "$path.operator"),
                "$path.operator",
            ),
            WorkflowValueCodec.decode(asObject(value["right"], "$path.right"), "$path.right"),
        )

        "logic" -> WorkflowAction.Logic(
            WorkflowCodecSupport.enumValue(
                WorkflowLogic.entries,
                JsonFields.string(value, "operator", "$path.operator"),
                "$path.operator",
            ),
        )

        "extract" -> WorkflowAction.Extract(
            WorkflowExtractionCodec.decode(asObject(value["operation"], "$path.operation"), "$path.operation"),
        )

        else -> JsonFields.fieldError("$path.type", "must be a known action type")
    }

    private fun encodeArguments(arguments: Map<String, WorkflowValue>): JsonValue.Object =
        JsonValue.Object.from(arguments.mapValues { WorkflowValueCodec.encode(it.value) })

    private fun decodeArguments(value: JsonValue.Object, path: String): Map<String, WorkflowValue> {
        val arguments = JsonFields.objectValue(value, "arguments", "$path.arguments")
        val decoded = LinkedHashMap<String, WorkflowValue>()
        arguments.keys().forEach { key ->
            decoded[key] = WorkflowValueCodec.decode(asObject(arguments[key], "$path.arguments.$key"), "$path.arguments.$key")
        }
        return java.util.Collections.unmodifiableMap(decoded)
    }

    private fun asObject(value: JsonValue?, path: String): JsonValue.Object =
        value as? JsonValue.Object ?: JsonFields.fieldError(path, "must be an object")
}
