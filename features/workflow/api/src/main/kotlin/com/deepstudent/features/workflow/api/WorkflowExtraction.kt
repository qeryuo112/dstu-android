package com.deepstudent.features.workflow.api

sealed interface WorkflowExtraction {
    data class Regex(val source: WorkflowValue, val pattern: String, val group: Int = 0, val defaultValue: String = "") :
        WorkflowExtraction

    data class Json(val source: WorkflowValue, val path: String, val defaultValue: String = "") : WorkflowExtraction

    data class Substring(val source: WorkflowValue, val start: Int, val length: Int = -1, val defaultValue: String = "") :
        WorkflowExtraction

    data class Concat(val values: List<WorkflowValue>) : WorkflowExtraction

    data class RandomInt(val min: Int, val max: Int, val fixed: Int? = null) : WorkflowExtraction

    data class RandomString(val length: Int, val charset: String, val fixed: String? = null) : WorkflowExtraction
}
