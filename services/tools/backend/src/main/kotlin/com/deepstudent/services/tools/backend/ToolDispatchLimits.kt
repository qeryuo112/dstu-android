package com.deepstudent.services.tools.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.tools.api.ToolDispatchCodes
import java.util.ArrayDeque

/**
 * Bounded structural checks run before canonical serialization. Depth, node count and a raw-text
 * lower bound are measured iteratively, and a container is only expanded after its width fits the
 * remaining node budget. The raw character count is a conservative lower bound on the JSON UTF-8
 * size (a UTF-16 unit is never wider than its UTF-8 encoding), so it rejects early without
 * false-rejecting a value that still fits the canonical byte contract.
 */
internal object ToolDispatchLimits {
    const val MAX_ARGUMENT_BYTES = 65_536
    const val MAX_DEPTH = 32
    const val MAX_NODES = 4_096

    fun argumentFailure(value: JsonValue): String? {
        shapeFailure(value, MAX_ARGUMENT_BYTES)?.let { return it }
        return if (canonicalBytes(value) > MAX_ARGUMENT_BYTES) ToolDispatchCodes.ARGUMENTS_TOO_LARGE else null
    }

    fun outputWithin(value: JsonValue, maxBytes: Int): Boolean = shapeFailure(value, maxBytes) == null && canonicalBytes(value) <= maxBytes

    private fun shapeFailure(value: JsonValue, maxRawChars: Int): String? {
        val stack = ArrayDeque<Pair<JsonValue, Int>>()
        stack.addLast(value to 1)
        var nodes = 0
        var rawChars = 0
        while (stack.isNotEmpty()) {
            val (current, depth) = stack.removeLast()
            if (depth > MAX_DEPTH) return ToolDispatchCodes.ARGUMENTS_TOO_DEEP
            nodes++
            if (nodes > MAX_NODES) return ToolDispatchCodes.ARGUMENTS_TOO_COMPLEX
            val added = pushChildren(current, nodes, stack, depth)
            if (added < 0) return ToolDispatchCodes.ARGUMENTS_TOO_COMPLEX
            rawChars += added
            if (rawChars > maxRawChars) return ToolDispatchCodes.ARGUMENTS_TOO_LARGE
        }
        return null
    }

    /**
     * Reserves node budget by container width first, then pushes children. Returns the raw-text
     * length contributed by this node, or -1 when the container is wider than the remaining budget.
     */
    private fun pushChildren(current: JsonValue, nodes: Int, stack: ArrayDeque<Pair<JsonValue, Int>>, depth: Int): Int = when (current) {
        is JsonValue.Object -> pushObject(current, nodes, stack, depth)
        is JsonValue.Array -> pushArray(current, nodes, stack, depth)
        is JsonValue.Text -> current.value.length
        is JsonValue.Number -> current.literal.length
        else -> 0
    }

    private fun pushObject(current: JsonValue.Object, nodes: Int, stack: ArrayDeque<Pair<JsonValue, Int>>, depth: Int): Int {
        val children = current.asMap()
        if (reserveChildren(children.size, nodes) == null) return -1
        var keys = 0
        for ((key, child) in children) {
            keys += key.length
            stack.addLast(child to depth + 1)
        }
        return keys
    }

    private fun pushArray(current: JsonValue.Array, nodes: Int, stack: ArrayDeque<Pair<JsonValue, Int>>, depth: Int): Int {
        if (reserveChildren(current.values.size, nodes) == null) return -1
        current.values.forEach { child -> stack.addLast(child to depth + 1) }
        return 0
    }

    /** Returns the number of children when they fit the remaining node budget, else null. */
    private fun reserveChildren(width: Int, nodes: Int): Int? = if (width > MAX_NODES - nodes) null else width

    private fun canonicalBytes(value: JsonValue): Int = value.canonical().toByteArray(Charsets.UTF_8).size
}
