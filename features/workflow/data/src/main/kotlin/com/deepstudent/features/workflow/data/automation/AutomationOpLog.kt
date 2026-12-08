package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger

internal object AutomationOpLog {
    fun info(logger: Logger, phase: String, id: String, result: String, startedNanos: Long) {
        logger.info(
            "workflow.automation",
            JsonValue.obj(
                "owner" to JsonValue.text("workflow.automation"),
                "phase" to JsonValue.text(phase),
                "result" to JsonValue.text(result),
                "automationId" to JsonValue.text(id),
                "durationMs" to JsonValue.integer((System.nanoTime() - startedNanos) / 1_000_000L),
            ),
        )
    }

    fun failure(logger: Logger, phase: String, id: String, startedNanos: Long, failure: Throwable) {
        logger.error(
            "workflow.automation",
            (failure as? DstuException)?.error ?: DstuError.internal("AUTOMATION_FAILURE", "automation operation failed"),
            JsonValue.obj(
                "owner" to JsonValue.text("workflow.automation"),
                "phase" to JsonValue.text(phase),
                "result" to JsonValue.text("failed"),
                "automationId" to JsonValue.text(id),
                "durationMs" to JsonValue.integer((System.nanoTime() - startedNanos) / 1_000_000L),
            ),
        )
    }
}
