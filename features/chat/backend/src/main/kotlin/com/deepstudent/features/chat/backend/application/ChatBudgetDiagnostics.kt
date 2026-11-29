package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.ClockChecks

internal fun Logger.budgetResult(task: TaskId, started: Long, denied: DstuException? = null) {
    val fields = JsonValue.Object.Builder().put("owner", "features/chat/backend")
        .put("stage", "reserve").put("status", if (denied == null) "admitted" else "denied")
        .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
    denied?.let { fields.put("reason", it.error.code) }
    runCatching {
        log(LogRecord(if (denied == null) LogLevel.INFO else LogLevel.WARN, "chat.budget.reserve", taskId = task, fields = fields.build()))
    }
}
