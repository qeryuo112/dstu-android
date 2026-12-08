package com.deepstudent.features.workflow.backend.schedule

import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

data class AutomationSlot(val instant: Instant, val disposition: AutomationDisposition)

enum class AutomationDisposition { RUN, SKIP }

data class AutomationDuePlan(val slots: List<AutomationSlot>, val next: Instant?)

object AutomationDue {
    fun plan(schedule: AutomationSchedule, catchUp: AutomationCatchUp, cursor: Instant?, now: Instant, zone: ZoneId): AutomationDuePlan {
        if (cursor == null) return AutomationDuePlan(emptyList(), null)
        if (cursor.isAfter(now)) return AutomationDuePlan(emptyList(), cursor)
        if (schedule.kind == AutomationScheduleKind.ONCE) return planOnce(schedule, catchUp, cursor, now, zone)
        return when (catchUp) {
            AutomationCatchUp.SKIP -> planSingle(schedule, cursor, now, zone, slotDisposition(cursor, now))
            AutomationCatchUp.RUN_ONCE -> planSingle(schedule, cursor, now, zone, AutomationDisposition.RUN)
            AutomationCatchUp.CATCH_UP_ALL -> planCatchUp(schedule, cursor, now, zone)
        }
    }

    private fun planOnce(
        schedule: AutomationSchedule,
        catchUp: AutomationCatchUp,
        cursor: Instant,
        now: Instant,
        zone: ZoneId,
    ): AutomationDuePlan {
        val slot = AutomationCalendar.next(schedule, cursor, zone)
        if (slot.isBefore(cursor)) return AutomationDuePlan(emptyList(), null)
        if (slot.isAfter(now)) return AutomationDuePlan(emptyList(), slot)
        val disposition =
            if (catchUp == AutomationCatchUp.SKIP) slotDisposition(slot, now) else AutomationDisposition.RUN
        return AutomationDuePlan(listOf(AutomationSlot(slot, disposition)), null)
    }

    private fun planSingle(
        schedule: AutomationSchedule,
        cursor: Instant,
        now: Instant,
        zone: ZoneId,
        disposition: AutomationDisposition,
    ): AutomationDuePlan = AutomationDuePlan(
        listOf(AutomationSlot(cursor, disposition)),
        AutomationCalendar.next(schedule, now, zone),
    )

    private fun planCatchUp(schedule: AutomationSchedule, cursor: Instant, now: Instant, zone: ZoneId): AutomationDuePlan {
        val slots = mutableListOf<AutomationSlot>()
        var scheduledFor = cursor
        while (!scheduledFor.isAfter(now) && slots.size < MAX_CATCH_UP_BATCH) {
            slots += AutomationSlot(scheduledFor, AutomationDisposition.RUN)
            scheduledFor = AutomationCalendar.next(schedule, scheduledFor, zone)
        }
        return AutomationDuePlan(slots, scheduledFor)
    }

    private fun slotDisposition(scheduledFor: Instant, now: Instant): AutomationDisposition =
        if (Duration.between(scheduledFor, now).toMillis() > SKIP_LATENESS_LIMIT_MILLIS) {
            AutomationDisposition.SKIP
        } else {
            AutomationDisposition.RUN
        }

    private const val MAX_CATCH_UP_BATCH = 5
    private const val SKIP_LATENESS_LIMIT_MILLIS = 30_000L
}
