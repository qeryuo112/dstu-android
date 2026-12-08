package com.deepstudent.app.scheduling.automation

import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.RuntimeWorkScheduler
import com.deepstudent.platform.background.scheduling.ScheduleId
import java.time.Instant

/** Production adapter: existing WorkManager scheduler, one-time unique work per occurrence. */
class RuntimeAutomationWakeups(private val scheduler: RuntimeWorkScheduler) : AutomationWakeupPort {
    override suspend fun enqueue(id: ScheduleId, occurrence: OccurrenceNo, at: Instant) {
        require(occurrence.value > 0) { "one-time work needs a positive occurrence" }
        scheduler.enqueueOneTime(id, occurrence, at)
    }

    override suspend fun cancelAll(id: ScheduleId) {
        scheduler.cancelAll(id)
    }
}
