package com.deepstudent.features.workflow.ui

import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind

/** Editable text for one automation schedule; every field stays a string until mapped honestly. */
data class ScheduleShapeFields(
    val kind: AutomationScheduleKind = AutomationScheduleKind.DAILY,
    val time: String = "09:00",
    val weekday: String = "1",
    /** Comma or space separated weekdays kept for multi-day weekly schedules. */
    val weekdays: String = "",
    val dayOfMonth: String = "1",
    val intervalMinutes: String = "30",
    val date: String = "",
    val timezone: String = "",
)

/** Only the fields the chosen kind accepts; invalid numbers stay null so shared validation fails honestly. */
fun ScheduleShapeFields.toSchedule(): AutomationSchedule {
    val timezone = timezone.trim().ifEmpty { null }
    return when (kind) {
        AutomationScheduleKind.DAILY, AutomationScheduleKind.WEEKDAYS ->
            AutomationSchedule(kind = kind, time = time.trim(), timezone = timezone)

        AutomationScheduleKind.WEEKLY -> weekly(timezone)

        AutomationScheduleKind.MONTHLY -> AutomationSchedule(
            kind = kind,
            time = time.trim(),
            dayOfMonth = dayOfMonth.trim().toIntOrNull(),
            timezone = timezone,
        )

        AutomationScheduleKind.INTERVAL -> AutomationSchedule(
            kind = kind,
            time = "",
            intervalMinutes = intervalMinutes.trim().toIntOrNull(),
        )

        AutomationScheduleKind.ONCE -> AutomationSchedule(
            kind = kind,
            time = time.trim(),
            date = date.trim().ifEmpty { null },
            timezone = timezone,
        )
    }
}

/** Multi-day weekly keeps a read-back list unless the user entered days; a single day uses the weekday field. */
private fun ScheduleShapeFields.weekly(timezone: String?): AutomationSchedule = when (val days = parseWeekdayList(weekdays)) {
    null -> AutomationSchedule(
        kind = AutomationScheduleKind.WEEKLY,
        time = time.trim(),
        weekday = weekday.trim().toIntOrNull(),
        timezone = timezone,
    )

    emptyList<Int>() -> AutomationSchedule(
        kind = AutomationScheduleKind.WEEKLY,
        time = time.trim(),
        weekday = weekday.trim().toIntOrNull(),
        timezone = timezone,
    )

    else -> AutomationSchedule(
        kind = AutomationScheduleKind.WEEKLY,
        time = time.trim(),
        weekday = days.first(),
        weekdays = days,
        timezone = timezone,
    )
}

/** Null when the text carries no day; [INVALID_WEEKDAY] keeps out-of-range input for shared validation to reject. */
fun parseWeekdayList(raw: String): List<Int>? {
    val parts = raw.split(',', ' ', '\t').filter(String::isNotBlank)
    if (parts.isEmpty()) return null
    return parts.map { it.trim().toIntOrNull()?.takeIf { day -> day in 0..6 } ?: INVALID_WEEKDAY }
}

/** Sentinel that no call can resolve, so duplicate or partial input fails shared validation. */
const val INVALID_WEEKDAY: Int = 7

fun AutomationSchedule.toShapeFields(): ScheduleShapeFields = ScheduleShapeFields(
    kind = kind,
    time = time,
    weekday = (weekday ?: weekdays?.minOrNull()?.takeIf { it in 0..6 } ?: 1).toString(),
    weekdays = weekdays.orEmpty().joinToString(",") { it.toString() },
    dayOfMonth = (dayOfMonth ?: 1).toString(),
    intervalMinutes = (intervalMinutes ?: 30).toString(),
    date = date.orEmpty(),
    timezone = timezone.orEmpty(),
)
