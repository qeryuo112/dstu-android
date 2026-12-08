package com.deepstudent.features.workflow.backend.execution

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowNodeState
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

internal object WorkflowExtractions {
    fun evaluate(operation: WorkflowExtraction, states: Map<String, WorkflowNodeState>, context: CoroutineContext): JsonValue =
        when (operation) {
            is WorkflowExtraction.Regex -> regex(operation, states, context)

            is WorkflowExtraction.Json -> json(operation, states)

            is WorkflowExtraction.Substring -> substring(operation, states)

            is WorkflowExtraction.Concat -> JsonValue.text(
                operation.values.joinToString(separator = "") { value ->
                    WorkflowValues.text(WorkflowValues.resolve(value, states))
                },
            )

            is WorkflowExtraction.RandomInt -> randomInt(operation)

            is WorkflowExtraction.RandomString -> randomString(operation)
        }

    private fun regex(operation: WorkflowExtraction.Regex, states: Map<String, WorkflowNodeState>, context: CoroutineContext): JsonValue {
        val source = WorkflowValues.text(WorkflowValues.resolve(operation.source, states))
        if (operation.pattern.isBlank()) return JsonValue.text(operation.defaultValue)
        val extracted = try {
            WorkflowRegexes.find(operation.pattern, operation.group, source, context) ?: operation.defaultValue
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (limit: WorkflowValueException) {
            throw limit
        } catch (failure: Exception) {
            operation.defaultValue
        }
        return JsonValue.text(extracted)
    }

    private fun json(operation: WorkflowExtraction.Json, states: Map<String, WorkflowNodeState>): JsonValue {
        val source = WorkflowValues.text(WorkflowValues.resolve(operation.source, states))
        if (operation.path.isBlank()) return JsonValue.text(operation.defaultValue)
        val root = runCatching { JsonValue.parse(source) }.getOrNull()
            ?: return JsonValue.text(operation.defaultValue)
        val target = jsonTarget(root, operation.path) ?: return JsonValue.text(operation.defaultValue)
        return target
    }

    private fun jsonTarget(root: JsonValue, path: String): JsonValue? {
        val trimmed = path.trim()
        if (trimmed == "$") return root
        var current: JsonValue = root
        for (segment in trimmed.split('.').map { it.trim() }.filter { it.isNotEmpty() && it != "$" }) {
            current = readJsonSegment(current, segment) ?: return null
        }
        return current
    }

    private fun readJsonSegment(start: JsonValue, segment: String): JsonValue? {
        val name = segment.substringBefore('[')
        var current: JsonValue? = if (name.isEmpty()) start else (start as? JsonValue.Object)?.get(name)
        var rest = segment.substringAfter('[', missingDelimiterValue = "")
        while (rest.isNotEmpty() && current != null) {
            val indexText = rest.substringBefore(']', missingDelimiterValue = "")
            val index = indexText.toIntOrNull() ?: return null
            current = (current as? JsonValue.Array)?.values?.getOrNull(index)
            rest = rest.substringAfter(']', missingDelimiterValue = "").let {
                if (it.isEmpty() || it.startsWith("[")) it.substringAfter('[', missingDelimiterValue = "") else ""
            }
        }
        return current
    }

    private fun substring(operation: WorkflowExtraction.Substring, states: Map<String, WorkflowNodeState>): JsonValue {
        val source = WorkflowValues.text(WorkflowValues.resolve(operation.source, states))
        if (source.isEmpty() || operation.start < 0 || operation.start > source.length) {
            return JsonValue.text(operation.defaultValue)
        }
        val endExclusive = if (operation.length < 0) {
            source.length
        } else {
            (operation.start.toLong() + operation.length.toLong()).coerceAtMost(source.length.toLong()).toInt()
        }
        if (endExclusive < operation.start) return JsonValue.text(operation.defaultValue)
        return JsonValue.text(source.substring(operation.start, endExclusive))
    }

    private fun randomInt(operation: WorkflowExtraction.RandomInt): JsonValue {
        operation.fixed?.let { return JsonValue.integer(it.toLong()) }
        val low = minOf(operation.min, operation.max)
        val high = maxOf(operation.min, operation.max)
        if (low == high) return JsonValue.integer(low.toLong())
        val value = Random.nextLong(low.toLong(), high.toLong() + 1L)
        return JsonValue.integer(value)
    }

    private fun randomString(operation: WorkflowExtraction.RandomString): JsonValue {
        operation.fixed?.let { return JsonValue.text(it) }
        if (operation.length <= 0) return JsonValue.text("")
        if (operation.length > MAX_RANDOM_STRING_CODE_POINTS) {
            throw WorkflowValueException(WorkflowCodes.NODE_FAILED)
        }
        if (operation.charset.isEmpty()) return JsonValue.text("")
        val builder = StringBuilder(operation.length)
        repeat(operation.length) {
            builder.append(operation.charset[Random.nextInt(operation.charset.length)])
        }
        return JsonValue.text(builder.toString())
    }

    private const val MAX_RANDOM_STRING_CODE_POINTS = 4096
}
