package com.deepstudent.features.workflow.backend.execution

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowComparison
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowValue
import java.math.BigDecimal

internal object WorkflowCodes {
    const val TRIGGER_UNAVAILABLE = "WORKFLOW_TRIGGER_UNAVAILABLE"
    const val INPUT_UNAVAILABLE = "WORKFLOW_INPUT_UNAVAILABLE"
    const val NODE_FAILED = "WORKFLOW_NODE_FAILED"
    const val COMPARE_TYPE = "WORKFLOW_COMPARE_TYPE"
    const val EXTRACT_MODE_UNAVAILABLE = "WORKFLOW_EXTRACT_MODE_UNAVAILABLE"
    const val REGEX_LIMIT = "WORKFLOW_REGEX_LIMIT"
}

internal class WorkflowValueException(val code: String) : Exception(code)

internal object WorkflowValues {
    fun resolve(value: WorkflowValue, states: Map<String, WorkflowNodeState>): JsonValue = when (value) {
        is WorkflowValue.Literal -> value.value

        is WorkflowValue.NodeOutput -> (states[value.nodeId] as? WorkflowNodeState.Succeeded)?.value
            ?: throw WorkflowValueException(WorkflowCodes.INPUT_UNAVAILABLE)
    }

    fun text(value: JsonValue): String = if (value is JsonValue.Text) value.value else value.literal()

    fun boolean(value: JsonValue): Boolean? = when (value) {
        is JsonValue.Bool -> value.value
        is JsonValue.Text -> booleanLike(value.value)
        else -> null
    }

    fun booleanLike(value: String): Boolean? = when (value.trim().lowercase()) {
        "true", "1", "yes", "y", "on" -> true
        "false", "0", "no", "n", "off" -> false
        else -> null
    }

    fun compare(left: JsonValue, operator: WorkflowComparison, right: JsonValue): Boolean = when (operator) {
        WorkflowComparison.EQ,
        WorkflowComparison.NE,
        WorkflowComparison.GT,
        WorkflowComparison.GTE,
        WorkflowComparison.LT,
        WorkflowComparison.LTE,
        -> compareOrdered(left, operator, right)

        WorkflowComparison.CONTAINS -> text(left).contains(text(right))

        WorkflowComparison.NOT_CONTAINS -> !text(left).contains(text(right))

        WorkflowComparison.IN -> inList(left, right)

        WorkflowComparison.NOT_IN -> !inList(left, right)
    }

    private fun compareOrdered(left: JsonValue, operator: WorkflowComparison, right: JsonValue): Boolean {
        val comparison = order(left, right)
        return when (operator) {
            WorkflowComparison.EQ -> comparison == 0
            WorkflowComparison.NE -> comparison != 0
            WorkflowComparison.GT -> comparison > 0
            WorkflowComparison.GTE -> comparison >= 0
            WorkflowComparison.LT -> comparison < 0
            WorkflowComparison.LTE -> comparison <= 0
            else -> error("non-ordered comparison operator: $operator")
        }
    }

    private fun order(left: JsonValue, right: JsonValue): Int {
        val leftNumber = decimalOrNull(left)
        val rightNumber = decimalOrNull(right)
        if (leftNumber != null && rightNumber != null) return leftNumber.compareTo(rightNumber)
        if (leftNumber != null || rightNumber != null) throw WorkflowValueException(WorkflowCodes.COMPARE_TYPE)
        return text(left).compareTo(text(right))
    }

    private fun inList(left: JsonValue, right: JsonValue): Boolean {
        val items = listItems(right).map { text(it).trim() }.filter { it.isNotEmpty() }
        if (items.isEmpty()) return false
        val itemNumbers = items.map(::decimalOrNull)
        val allNumbers = itemNumbers.all { it != null }
        val allText = itemNumbers.all { it == null }
        if (!allNumbers && !allText) throw WorkflowValueException(WorkflowCodes.COMPARE_TYPE)
        val leftNumber = decimalOrNull(left)
        return if (allNumbers) {
            val target = leftNumber ?: throw WorkflowValueException(WorkflowCodes.COMPARE_TYPE)
            itemNumbers.filterNotNull().any { it.compareTo(target) == 0 }
        } else {
            if (leftNumber != null) throw WorkflowValueException(WorkflowCodes.COMPARE_TYPE)
            items.contains(text(left))
        }
    }

    private fun listItems(right: JsonValue): List<JsonValue> {
        val direct = right as? JsonValue.Array
        if (direct != null) return direct.values
        val parsed = runCatching { JsonValue.parse(text(right)) }.getOrNull()
        if (parsed is JsonValue.Array) return parsed.values
        return text(right).split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { JsonValue.text(it) }
    }

    private fun decimalOrNull(value: JsonValue): BigDecimal? = when (value) {
        is JsonValue.Number -> BigDecimal(value.literal)
        is JsonValue.Text -> decimalOrNull(value.value.trim())
        else -> null
    }

    private fun decimalOrNull(literal: String): BigDecimal? =
        if (literal.isEmpty()) null else runCatching { BigDecimal(literal) }.getOrNull()
}
