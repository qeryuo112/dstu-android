package com.deepstudent.features.workflow.backend.execution

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowExtractionEdgesTest {
    @Test
    fun cancelledJobPropagatesFromRegexEvaluation() {
        val job = Job()
        job.cancel()

        assertThrows(CancellationException::class.java) {
            WorkflowExtractions.evaluate(
                WorkflowExtraction.Regex(WorkflowValue.Literal(JsonValue.text("abc")), "a", 0, "fallback"),
                emptyMap(),
                job,
            )
        }
    }

    @Test
    fun explicitJsonNullIsAValueNotAMissingPath() {
        val extraction = WorkflowExtraction.Json(
            WorkflowValue.Literal(JsonValue.text("""{"a":[null]}""")),
            "a[0]",
            "missing",
        )

        val result = WorkflowExtractions.evaluate(extraction, emptyMap(), Job())

        assertEquals(JsonValue.Null, result)
    }

    @Test
    fun substringWithMaxLengthIsClampedNotOverflowed() {
        val extraction = WorkflowExtraction.Substring(
            WorkflowValue.Literal(JsonValue.text("abcdef")),
            2,
            Int.MAX_VALUE,
            "fallback",
        )

        val result = WorkflowExtractions.evaluate(extraction, emptyMap(), Job())

        assertTrue(result is JsonValue.Text)
        assertEquals("cdef", (result as JsonValue.Text).value)
    }
}
