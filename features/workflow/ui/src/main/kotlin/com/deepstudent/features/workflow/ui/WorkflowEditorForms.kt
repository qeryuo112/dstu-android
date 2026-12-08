package com.deepstudent.features.workflow.ui

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowComparison
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowLogic
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowPosition
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue

internal enum class NodeKind { TRIGGER_MANUAL, TRIGGER_SCHEDULE, TOOL, AGENT, CONDITION, LOGIC, EXTRACT }

internal enum class ExtractionKind { REGEX, JSON, SUBSTRING, CONCAT, RANDOM_INT, RANDOM_STRING }

internal enum class ValueMode { LITERAL, REF }

internal data class ValueForm(
    val original: WorkflowValue?,
    val mode: ValueMode,
    val text: String,
    val ref: String,
    val changed: Boolean = false,
) {
    fun toValue(): WorkflowValue {
        if (!changed && original != null) return original
        return when (mode) {
            ValueMode.REF -> WorkflowValue.NodeOutput(ref)
            ValueMode.LITERAL -> WorkflowValue.Literal(parseWorkflowLiteral(text))
        }
    }

    companion object {
        fun of(value: WorkflowValue?): ValueForm = when (value) {
            is WorkflowValue.NodeOutput -> ValueForm(value, ValueMode.REF, "", value.nodeId)
            is WorkflowValue.Literal -> ValueForm(value, ValueMode.LITERAL, value.value.literal(), "")
            null -> ValueForm(null, ValueMode.LITERAL, "", "")
        }
    }
}

internal fun parseWorkflowLiteral(text: String): JsonValue = try {
    JsonValue.parse(text)
} catch (_: Exception) {
    JsonValue.text(text)
}

internal fun intOr(text: String, fallback: Int): Int = text.toIntOrNull() ?: fallback

internal data class NodeIdentity(val id: String, val name: String, val x: String, val y: String)

internal data class ToolForm(val toolName: String, val arguments: List<Pair<String, ValueForm>>)

internal data class NodeValueForms(
    val agentPrompt: ValueForm,
    val conditionLeft: ValueForm,
    val conditionRight: ValueForm,
    val comparison: WorkflowComparison,
    val logic: WorkflowLogic,
)

internal sealed interface ExtractionForm {
    val source: ValueForm?

    data class Regex(override val source: ValueForm, val pattern: String, val group: String, val defaultValue: String) : ExtractionForm

    data class Json(override val source: ValueForm, val path: String, val defaultValue: String) : ExtractionForm

    data class Substring(override val source: ValueForm, val start: String, val length: String, val defaultValue: String) : ExtractionForm

    data class Concat(val values: List<ValueForm>) : ExtractionForm {
        override val source: ValueForm? = null
    }

    data class RandomInt(val min: String, val max: String, val fixed: String) : ExtractionForm {
        override val source: ValueForm? = null
    }

    data class RandomString(val length: String, val charset: String, val fixed: String) : ExtractionForm {
        override val source: ValueForm? = null
    }
}

internal fun extractionForm(operation: WorkflowExtraction?, source: ValueForm): ExtractionForm = when (operation) {
    is WorkflowExtraction.Regex -> ExtractionForm.Regex(source, operation.pattern, operation.group.toString(), operation.defaultValue)

    is WorkflowExtraction.Json -> ExtractionForm.Json(source, operation.path, operation.defaultValue)

    is WorkflowExtraction.Substring -> ExtractionForm.Substring(
        source,
        operation.start.toString(),
        operation.length.toString(),
        operation.defaultValue,
    )

    is WorkflowExtraction.Concat -> ExtractionForm.Concat(operation.values.map { ValueForm.of(it) })

    is WorkflowExtraction.RandomInt -> ExtractionForm.RandomInt(
        operation.min.toString(),
        operation.max.toString(),
        operation.fixed?.toString().orEmpty(),
    )

    is WorkflowExtraction.RandomString -> ExtractionForm.RandomString(
        operation.length.toString(),
        operation.charset,
        operation.fixed.orEmpty(),
    )

    null -> ExtractionForm.Regex(source, "", "0", "")
}

internal fun extractionKindOf(form: ExtractionForm): ExtractionKind = when (form) {
    is ExtractionForm.Regex -> ExtractionKind.REGEX
    is ExtractionForm.Json -> ExtractionKind.JSON
    is ExtractionForm.Substring -> ExtractionKind.SUBSTRING
    is ExtractionForm.Concat -> ExtractionKind.CONCAT
    is ExtractionForm.RandomInt -> ExtractionKind.RANDOM_INT
    is ExtractionForm.RandomString -> ExtractionKind.RANDOM_STRING
}

internal fun defaultExtractionForm(kind: ExtractionKind, source: ValueForm): ExtractionForm = when (kind) {
    ExtractionKind.REGEX -> ExtractionForm.Regex(source, "", "0", "")
    ExtractionKind.JSON -> ExtractionForm.Json(source, "", "")
    ExtractionKind.SUBSTRING -> ExtractionForm.Substring(source, "0", "-1", "")
    ExtractionKind.CONCAT -> ExtractionForm.Concat(emptyList())
    ExtractionKind.RANDOM_INT -> ExtractionForm.RandomInt("0", "0", "")
    ExtractionKind.RANDOM_STRING -> ExtractionForm.RandomString("0", "abcdefghijklmnopqrstuvwxyz0123456789", "")
}

internal fun ExtractionForm.toOperation(): WorkflowExtraction = when (this) {
    is ExtractionForm.Regex -> WorkflowExtraction.Regex(source.toValue(), pattern, intOr(group, 0), defaultValue)
    is ExtractionForm.Json -> WorkflowExtraction.Json(source.toValue(), path, defaultValue)
    is ExtractionForm.Substring -> WorkflowExtraction.Substring(source.toValue(), intOr(start, 0), intOr(length, -1), defaultValue)
    is ExtractionForm.Concat -> WorkflowExtraction.Concat(values.map { it.toValue() })
    is ExtractionForm.RandomInt -> WorkflowExtraction.RandomInt(intOr(min, 0), intOr(max, 0), fixed.toIntOrNull())
    is ExtractionForm.RandomString -> WorkflowExtraction.RandomString(intOr(length, 0), charset, fixed.ifEmpty { null })
}

internal data class NodeForm(
    val identity: NodeIdentity,
    val kind: NodeKind,
    val tool: ToolForm,
    val values: NodeValueForms,
    val extraction: ExtractionForm,
) {
    val id: String get() = identity.id

    val name: String get() = identity.name

    fun toPosition(): WorkflowPosition = WorkflowPosition(intOr(identity.x, 0), intOr(identity.y, 0))

    fun toAction(): WorkflowAction = when (kind) {
        NodeKind.TRIGGER_MANUAL -> WorkflowAction.Trigger(WorkflowTrigger.MANUAL)

        NodeKind.TRIGGER_SCHEDULE -> WorkflowAction.Trigger(WorkflowTrigger.SCHEDULE)

        NodeKind.TOOL -> WorkflowAction.Tool(tool.toolName, tool.arguments.associate { it.first to it.second.toValue() })

        NodeKind.AGENT -> WorkflowAction.Agent(values.agentPrompt.toValue())

        NodeKind.CONDITION -> WorkflowAction.Condition(
            values.conditionLeft.toValue(),
            values.comparison,
            values.conditionRight.toValue(),
        )

        NodeKind.LOGIC -> WorkflowAction.Logic(values.logic)

        NodeKind.EXTRACT -> WorkflowAction.Extract(extraction.toOperation())
    }

    companion object {
        fun from(node: WorkflowNode): NodeForm {
            val action = node.action
            val extraction = (action as? WorkflowAction.Extract)?.operation
            val source = when (extraction) {
                is WorkflowExtraction.Regex -> ValueForm.of(extraction.source)
                is WorkflowExtraction.Json -> ValueForm.of(extraction.source)
                is WorkflowExtraction.Substring -> ValueForm.of(extraction.source)
                else -> ValueForm.of(null)
            }
            return NodeForm(
                identity = NodeIdentity(node.id, node.name, node.position.x.toString(), node.position.y.toString()),
                kind = kindOf(action),
                tool = ToolForm(
                    (action as? WorkflowAction.Tool)?.name.orEmpty(),
                    (action as? WorkflowAction.Tool)?.arguments.orEmpty().map { (key, value) -> key to ValueForm.of(value) },
                ),
                values = NodeValueForms(
                    agentPrompt = ValueForm.of((action as? WorkflowAction.Agent)?.prompt),
                    conditionLeft = ValueForm.of((action as? WorkflowAction.Condition)?.left),
                    conditionRight = ValueForm.of((action as? WorkflowAction.Condition)?.right),
                    comparison = (action as? WorkflowAction.Condition)?.operator ?: WorkflowComparison.EQ,
                    logic = (action as? WorkflowAction.Logic)?.operator ?: WorkflowLogic.AND,
                ),
                extraction = extractionForm(extraction, source),
            )
        }

        fun new(availableTools: List<String>, nodes: List<String>): NodeForm = NodeForm(
            identity = NodeIdentity("", "", "0", "0"),
            kind = NodeKind.TOOL,
            tool = ToolForm(availableTools.firstOrNull().orEmpty(), emptyList()),
            values = NodeValueForms(
                agentPrompt = ValueForm.of(null),
                conditionLeft = ValueForm.of(null),
                conditionRight = ValueForm.of(null),
                comparison = WorkflowComparison.EQ,
                logic = WorkflowLogic.AND,
            ),
            extraction = defaultExtractionForm(
                ExtractionKind.REGEX,
                ValueForm.of(nodes.firstOrNull()?.let { WorkflowValue.NodeOutput(it) }),
            ),
        )

        private fun kindOf(action: WorkflowAction): NodeKind = when (action) {
            is WorkflowAction.Trigger -> if (action.kind == WorkflowTrigger.SCHEDULE) NodeKind.TRIGGER_SCHEDULE else NodeKind.TRIGGER_MANUAL
            is WorkflowAction.Tool -> NodeKind.TOOL
            is WorkflowAction.Agent -> NodeKind.AGENT
            is WorkflowAction.Condition -> NodeKind.CONDITION
            is WorkflowAction.Logic -> NodeKind.LOGIC
            is WorkflowAction.Extract -> NodeKind.EXTRACT
        }
    }
}

internal fun edgeRule(type: String, expected: Boolean, pattern: String): WorkflowEdgeRule = when (type) {
    "on_success" -> WorkflowEdgeRule.OnSuccess
    "on_error" -> WorkflowEdgeRule.OnError
    "boolean_true" -> WorkflowEdgeRule.BooleanResult(true)
    "boolean_false" -> WorkflowEdgeRule.BooleanResult(false)
    "text_match" -> WorkflowEdgeRule.TextMatch(pattern)
    else -> WorkflowEdgeRule.Default
}
