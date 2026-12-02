package com.deepstudent.features.chat.backend.subagent

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.core.common.time.MonotonicClock
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentParent

internal class SubagentTrace(private val logger: Logger, private val clock: MonotonicClock) {
    fun start(): Long = clock.nowNanos()

    fun record(parent: SubagentParent, stage: String, state: String, runId: String? = null, started: Long? = null) =
        record(parent.owner, parent.correlationId, stage, state, runId, started)

    fun record(owner: SubagentOwner, correlation: CorrelationId?, stage: String, state: String, runId: String?, started: Long?) {
        val fields = JsonValue.Object.Builder().put("owner", "chat/subagent").put("stage", stage).put("state", state)
        runId?.let { fields.put("run_id", it) }
        started?.let { ClockChecks.monotonicElapsedMillis(it, clock.nowNanos()) }?.let { fields.put("duration_ms", it) }
        try {
            logger.log(LogRecord(LogLevel.INFO, "chat.subagent", owner.task.taskId, correlation, fields.build()))
        } catch (_: Exception) {
            // Logging does not change committed state.
        }
    }
}
