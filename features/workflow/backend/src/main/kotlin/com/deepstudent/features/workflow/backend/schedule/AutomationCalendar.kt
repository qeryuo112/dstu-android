package com.deepstudent.features.workflow.backend.schedule

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

object AutomationCalendar {
    fun validate(schedule: AutomationSchedule, now: Instant, deviceZone: ZoneId) {
        validateCommon(schedule)
        when (schedule.kind) {
            AutomationScheduleKind.DAILY -> validateDaily(schedule)
            AutomationScheduleKind.WEEKLY -> validateWeekly(schedule)
            AutomationScheduleKind.WEEKDAYS -> validateWeekdays(schedule)
            AutomationScheduleKind.MONTHLY -> validateMonthly(schedule)
            AutomationScheduleKind.INTERVAL -> validateInterval(schedule)
            AutomationScheduleKind.ONCE -> validateOnce(schedule, now, deviceZone)
        }
    }

    fun normalize(schedule: AutomationSchedule): AutomationSchedule {
        val weekdays = schedule.weekdays ?: return schedule
        if (schedule.kind != AutomationScheduleKind.WEEKLY) return schedule
        val sorted = weekdays.distinct().sorted()
        return when (sorted.size) {
            0 -> schedule.copy(weekdays = null)
            1 -> schedule.copy(weekday = sorted[0], weekdays = null)
            else -> schedule.copy(weekday = sorted[0], weekdays = sorted)
        }
    }

    fun next(schedule: AutomationSchedule, after: Instant, deviceZone: ZoneId): Instant = when (schedule.kind) {
        AutomationScheduleKind.INTERVAL -> after.plusSeconds(intervalSeconds(schedule))
        AutomationScheduleKind.ONCE -> resolveOnce(schedule, deviceZone)
        else -> nextCalendarSlot(schedule, after, zoneOf(schedule, deviceZone))
    }
}

private const val INVALID_SCHEDULE_CODE = "AUTOMATION_SCHEDULE_INVALID"
private const val DEFAULT_INTERVAL_MINUTES = 30
private const val MAX_GAP_MINUTES = 180
private const val ONCE_PAST_GRACE_SECONDS = 60L
private const val MIN_INTERVAL_MINUTES = 5
private const val MAX_INTERVAL_MINUTES = 1440
private val TIME_PATTERN = Regex("[0-9]{2}:[0-9]{2}")
private val DATE_PATTERN = Regex("([0-9]{4})-([0-9]{2})-([0-9]{2})")

private fun invalidSchedule(): Nothing = throw DstuException(DstuError.validation(INVALID_SCHEDULE_CODE, "invalid automation schedule"))

private fun validateCommon(schedule: AutomationSchedule) {
    schedule.timezone?.let { timezone ->
        if (timezone !in ZoneId.getAvailableZoneIds()) invalidSchedule()
    }
    if (schedule.kind != AutomationScheduleKind.ONCE && schedule.date != null) invalidSchedule()
    if (schedule.kind != AutomationScheduleKind.WEEKLY && schedule.weekdays != null) invalidSchedule()
}

private fun validateDaily(schedule: AutomationSchedule) {
    parseScheduleTime(schedule.time)
    if (schedule.weekday != null || schedule.intervalMinutes != null || schedule.dayOfMonth != null) invalidSchedule()
}

private fun validateWeekly(schedule: AutomationSchedule) {
    parseScheduleTime(schedule.time)
    val weekdays = schedule.weekdays
    val weekday = schedule.weekday
    if (weekdays != null) {
        validateWeekdayList(weekdays)
        if (weekday != null && !isWeekday(weekday)) invalidSchedule()
    } else {
        val single = weekday ?: invalidSchedule()
        if (!isWeekday(single)) invalidSchedule()
    }
    if (schedule.intervalMinutes != null || schedule.dayOfMonth != null) invalidSchedule()
}

private fun validateWeekdays(schedule: AutomationSchedule) {
    parseScheduleTime(schedule.time)
    if (schedule.weekday != null || schedule.intervalMinutes != null || schedule.dayOfMonth != null) invalidSchedule()
}

private fun validateMonthly(schedule: AutomationSchedule) {
    parseScheduleTime(schedule.time)
    val day = schedule.dayOfMonth ?: invalidSchedule()
    if (day !in 1..31) invalidSchedule()
    if (schedule.weekday != null || schedule.intervalMinutes != null) invalidSchedule()
}

private fun validateInterval(schedule: AutomationSchedule) {
    if (schedule.time.trim().isNotEmpty() || schedule.timezone != null) invalidSchedule()
    if (schedule.weekday != null || schedule.dayOfMonth != null) invalidSchedule()
    val minutes = schedule.intervalMinutes ?: invalidSchedule()
    if (minutes !in MIN_INTERVAL_MINUTES..MAX_INTERVAL_MINUTES) invalidSchedule()
}

private fun validateOnce(schedule: AutomationSchedule, now: Instant, deviceZone: ZoneId) {
    val time = parseScheduleTime(schedule.time)
    val date = parseScheduleDate(schedule.date)
    if (schedule.weekday != null || schedule.intervalMinutes != null || schedule.dayOfMonth != null) invalidSchedule()
    val slot = resolveWallTime(date, time, zoneOf(schedule, deviceZone))
    if (slot.plusSeconds(ONCE_PAST_GRACE_SECONDS).isBefore(now)) invalidSchedule()
}

private fun validateWeekdayList(weekdays: List<Int>) {
    if (weekdays.isEmpty() || weekdays.distinct().size != weekdays.size || weekdays.any { !isWeekday(it) }) {
        invalidSchedule()
    }
}

private fun isWeekday(value: Int): Boolean = value in 0..6

internal fun parseScheduleTime(raw: String): LocalTime {
    val text = raw.trim()
    if (!TIME_PATTERN.matches(text)) invalidSchedule()
    val hour = text.substring(0, 2).toInt()
    val minute = text.substring(3, 5).toInt()
    if (hour > 23 || minute > 59) invalidSchedule()
    return LocalTime.of(hour, minute)
}

private fun parseScheduleDate(raw: String?): LocalDate {
    val text = raw?.trim().orEmpty()
    val match = DATE_PATTERN.matchEntire(text) ?: invalidSchedule()
    return runCatching {
        LocalDate.of(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
    }.getOrElse { invalidSchedule() }
}

internal fun zoneOf(schedule: AutomationSchedule, deviceZone: ZoneId): ZoneId = schedule.timezone?.let { timezone ->
    if (timezone !in ZoneId.getAvailableZoneIds()) invalidSchedule()
    runCatching { ZoneId.of(timezone) }.getOrElse { invalidSchedule() }
} ?: deviceZone

internal fun resolveWallTime(date: LocalDate, time: LocalTime, zone: ZoneId): Instant {
    val requested = LocalDateTime.of(date, time)
    for (offsetMinutes in 0..MAX_GAP_MINUTES) {
        val wall = requested.plusMinutes(offsetMinutes.toLong())
        val offsets = zone.rules.getValidOffsets(wall)
        if (offsets.isNotEmpty()) return earliestInstant(wall, offsets)
    }
    invalidSchedule()
}

private fun earliestInstant(wall: LocalDateTime, offsets: List<ZoneOffset>): Instant =
    offsets.minOf { offset -> wall.atOffset(offset).toInstant() }

private fun intervalSeconds(schedule: AutomationSchedule): Long = (schedule.intervalMinutes ?: DEFAULT_INTERVAL_MINUTES).toLong() * 60L

private fun resolveOnce(schedule: AutomationSchedule, deviceZone: ZoneId): Instant {
    val date = parseScheduleDate(schedule.date)
    val time = parseScheduleTime(schedule.time)
    return resolveWallTime(date, time, zoneOf(schedule, deviceZone))
}

private fun nextCalendarSlot(schedule: AutomationSchedule, after: Instant, zone: ZoneId): Instant {
    val start = after.atZone(zone).toLocalDate()
    val horizon = if (schedule.kind == AutomationScheduleKind.MONTHLY) 40 else 8
    val time = parseScheduleTime(schedule.time)
    for (dayOffset in 0 until horizon) {
        val date = start.plusDays(dayOffset.toLong())
        if (!matchesDate(schedule, date)) continue
        val slot = resolveWallTime(date, time, zone)
        if (dayOffset == 0 && !slot.isAfter(after)) continue
        return slot
    }
    invalidSchedule()
}

private fun matchesDate(schedule: AutomationSchedule, date: LocalDate): Boolean = when (schedule.kind) {
    AutomationScheduleKind.DAILY -> true
    AutomationScheduleKind.WEEKLY -> date.weekday() in effectiveWeekdays(schedule)
    AutomationScheduleKind.WEEKDAYS -> date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY
    AutomationScheduleKind.MONTHLY -> date.dayOfMonth == monthlyDay(schedule, date)
    else -> false
}

private fun effectiveWeekdays(schedule: AutomationSchedule): List<Int> {
    val values = schedule.weekdays?.takeIf { it.isNotEmpty() } ?: listOfNotNull(schedule.weekday)
    return values.distinct().sorted()
}

private fun monthlyDay(schedule: AutomationSchedule, date: LocalDate): Int {
    val requested = schedule.dayOfMonth ?: invalidSchedule()
    return minOf(requested, date.lengthOfMonth())
}

private fun LocalDate.weekday(): Int = dayOfWeek.value % 7
