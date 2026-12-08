package com.deepstudent.features.workflow.backend.execution

import kotlinx.coroutines.ensureActive
import kotlin.coroutines.CoroutineContext

internal object WorkflowRegexes {
    fun find(pattern: String, group: Int, source: String, context: CoroutineContext): String? {
        val match = try {
            regex(pattern, context).find(BoundedText(source, MAX_INPUT_CODE_POINTS, context))
        } catch (failure: StackOverflowError) {
            throw WorkflowValueException(WorkflowCodes.REGEX_LIMIT)
        }
        return match?.groups?.get(group)?.value?.toString()
    }

    fun contains(pattern: String, source: String, context: CoroutineContext): Boolean = try {
        regex(pattern, context).containsMatchIn(BoundedText(source, MAX_INPUT_CODE_POINTS, context))
    } catch (failure: StackOverflowError) {
        throw WorkflowValueException(WorkflowCodes.REGEX_LIMIT)
    }

    fun validate(pattern: String) {
        if (pattern.codePointCount(0, pattern.length) > MAX_PATTERN_CODE_POINTS) {
            throw WorkflowValueException(WorkflowCodes.REGEX_LIMIT)
        }
        try {
            Regex(pattern)
        } catch (failure: Exception) {
            throw WorkflowValueException(WorkflowCodes.NODE_FAILED)
        }
    }

    private fun regex(pattern: String, context: CoroutineContext): Regex {
        validate(pattern)
        context.ensureActive()
        return try {
            Regex(pattern)
        } catch (failure: Exception) {
            throw WorkflowValueException(WorkflowCodes.NODE_FAILED)
        } catch (failure: StackOverflowError) {
            throw WorkflowValueException(WorkflowCodes.REGEX_LIMIT)
        }
    }

    private class BoundedText(private val value: String, private val maxCodePoints: Int, private val context: CoroutineContext) :
        CharSequence {
        private var accesses = 0

        init {
            if (value.codePointCount(0, value.length) > maxCodePoints) {
                throw WorkflowValueException(WorkflowCodes.REGEX_LIMIT)
            }
        }

        override val length: Int get() = value.length

        override fun get(index: Int): Char {
            accesses += 1
            if (accesses > MAX_CHAR_ACCESSES) throw WorkflowValueException(WorkflowCodes.REGEX_LIMIT)
            if (accesses % ACCESS_CHECK_INTERVAL == 0) context.ensureActive()
            return value[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            BoundedText(value.substring(startIndex, endIndex), maxCodePoints, context)

        override fun toString(): String = value
    }

    private const val MAX_PATTERN_CODE_POINTS = 256
    private const val MAX_INPUT_CODE_POINTS = 16384
    private const val MAX_CHAR_ACCESSES = 100_000
    private const val ACCESS_CHECK_INTERVAL = 1024
}
