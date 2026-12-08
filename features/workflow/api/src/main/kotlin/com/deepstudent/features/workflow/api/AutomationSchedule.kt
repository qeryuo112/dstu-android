package com.deepstudent.features.workflow.api

data class AutomationSchedule(
    val kind: AutomationScheduleKind,
    val time: String = "",
    val weekday: Int? = null,
    val weekdays: List<Int>? = null,
    val dayOfMonth: Int? = null,
    val intervalMinutes: Int? = null,
    val date: String? = null,
    val timezone: String? = null,
)

enum class AutomationScheduleKind { DAILY, WEEKLY, WEEKDAYS, MONTHLY, INTERVAL, ONCE }

enum class AutomationCatchUp { SKIP, RUN_ONCE, CATCH_UP_ALL }
