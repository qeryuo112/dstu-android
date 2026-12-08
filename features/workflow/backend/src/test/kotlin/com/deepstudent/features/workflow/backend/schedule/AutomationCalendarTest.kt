package com.deepstudent.features.workflow.backend.schedule

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class AutomationCalendarTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val utc = ZoneId.of("UTC")
    private val newYork = ZoneId.of("America/New_York")

    @Test
    fun dailyAcceptsOnlyStrictAsciiHhmmWithOptionalTrim() {
        val invalidTimes =
            listOf("", "9:30", "09:3", "009:30", "09:030", "09-30", "09:30:00", "09 :30", "24:00", "09:60", "０９:３０")
        for (invalid in invalidTimes) {
            assertInvalid { AutomationCalendar.validate(daily("07:00").copy(time = invalid), NOW, shanghai) }
        }
        AutomationCalendar.validate(daily(" 07:00\n"), NOW, shanghai)
        AutomationCalendar.validate(daily("00:00"), NOW, shanghai)
        AutomationCalendar.validate(daily("23:59"), NOW, shanghai)
    }

    @Test
    fun weeklyRequiresUniqueLegalWeekdays() {
        assertInvalid { AutomationCalendar.validate(weekly("08:00"), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("08:00", weekdays = emptyList()), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("08:00", weekdays = listOf(1, 1)), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("08:00", weekdays = listOf(7)), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("08:00", weekdays = listOf(-1)), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("08:00", weekday = 7), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("08:00", weekday = -1), NOW, utc) }
        AutomationCalendar.validate(weekly("08:00", weekday = 0), NOW, utc)
        AutomationCalendar.validate(weekly("08:00", weekday = 6), NOW, utc)
        AutomationCalendar.validate(weekly("08:00", weekdays = listOf(1, 3, 5)), NOW, utc)
        AutomationCalendar.validate(weekly("08:00", weekday = 1, weekdays = listOf(1, 3, 5)), NOW, utc)
    }

    @Test
    fun normalizeWeeklySortsMultiSelectionAndCollapsesSingle() {
        val multi = AutomationCalendar.normalize(weekly("08:00", weekday = 6, weekdays = listOf(5, 3, 1, 3)))
        assertEquals(1, multi.weekday)
        assertEquals(listOf(1, 3, 5), multi.weekdays)

        val single = AutomationCalendar.normalize(weekly("08:00", weekdays = listOf(4)))
        assertEquals(4, single.weekday)
        assertEquals(null, single.weekdays)

        val empty = AutomationCalendar.normalize(weekly("08:00", weekdays = emptyList()))
        assertEquals(null, empty.weekday)
        assertEquals(null, empty.weekdays)

        val plain = AutomationSchedule(AutomationScheduleKind.WEEKLY, time = "08:00", weekday = 2)
        assertEquals(plain, AutomationCalendar.normalize(plain))

        val daily = daily("08:00")
        assertEquals(daily, AutomationCalendar.normalize(daily))
    }

    @Test
    fun intervalBoundsAndFieldExclusivity() {
        AutomationCalendar.validate(interval(5), NOW, utc)
        AutomationCalendar.validate(interval(1440), NOW, utc)
        assertInvalid { AutomationCalendar.validate(interval(4), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(interval(1441), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(interval(null), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(interval(30).copy(time = "09:00"), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(interval(30).copy(timezone = "UTC"), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(interval(30).copy(weekday = 1), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(interval(30).copy(dayOfMonth = 1), NOW, utc) }
        AutomationCalendar.validate(interval(30).copy(time = "   "), NOW, utc)
    }

    @Test
    fun monthlyRequiresAndBoundsDayOfMonth() {
        AutomationCalendar.validate(monthly("09:00", 31), NOW, utc)
        assertInvalid { AutomationCalendar.validate(monthly("09:00", null), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(monthly("09:00", 0), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(monthly("09:00", 32), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(monthly("09:00", 15).copy(weekday = 1), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(monthly("09:00", 15).copy(intervalMinutes = 30), NOW, utc) }
    }

    @Test
    fun onceRequiresRealDateAndRejectsPastBeyondGrace() {
        val now = Instant.parse("2026-07-08T02:00:00Z")
        assertInvalid { AutomationCalendar.validate(once("2026-08-01", time = ""), now, utc) }
        assertInvalid { AutomationCalendar.validate(once("2026-02-30"), now, utc) }
        assertInvalid { AutomationCalendar.validate(once("2026-13-01"), now, utc) }
        assertInvalid { AutomationCalendar.validate(once("not-a-date"), now, utc) }
        assertInvalid { AutomationCalendar.validate(once("2026-07-08", "09:58"), now, shanghai) }
        assertInvalid {
            AutomationCalendar.validate(once("2026-07-08", "09:59"), now.plusSeconds(1), shanghai)
        }
        AutomationCalendar.validate(once("2026-07-08", "09:59"), now, shanghai)
        assertInvalid { AutomationCalendar.validate(once("2026-08-01").copy(weekday = 1), now, utc) }
        assertInvalid { AutomationCalendar.validate(once("2026-08-01").copy(intervalMinutes = 30), now, utc) }
        assertInvalid { AutomationCalendar.validate(once("2026-08-01").copy(dayOfMonth = 1), now, utc) }
    }

    @Test
    fun timezoneMustBeExplicitIanaIdNotOffsetForm() {
        AutomationCalendar.validate(daily("07:00").copy(timezone = "America/New_York"), NOW, utc)
        AutomationCalendar.validate(daily("07:00").copy(timezone = "UTC"), NOW, utc)
        for (invalid in listOf("Not/AZone", "+08:00", "Z", "-05:00", "GMT+8", "UT", "america/new_york")) {
            assertInvalid { AutomationCalendar.validate(daily("07:00").copy(timezone = invalid), NOW, utc) }
        }
    }

    @Test
    fun everyKindRejectsForeignFrozenFields() {
        assertInvalid { AutomationCalendar.validate(daily("07:00").copy(date = "2026-08-01"), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(daily("07:00").copy(weekday = 1), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(daily("07:00").copy(intervalMinutes = 30), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(daily("07:00").copy(dayOfMonth = 1), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("07:00", weekday = 1).copy(intervalMinutes = 30), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("07:00", weekday = 1).copy(dayOfMonth = 1), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekly("07:00", weekday = 1).copy(date = "2026-08-01"), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekdays("07:00").copy(weekday = 1), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekdays("07:00").copy(dayOfMonth = 1), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekdays("07:00").copy(intervalMinutes = 30), NOW, utc) }
        assertInvalid { AutomationCalendar.validate(weekdays("07:00").copy(weekdays = listOf(1)), NOW, utc) }
    }

    @Test
    fun dailyNextIsStrictlyFutureInDeviceZone() {
        val schedule = daily("07:00")
        assertEquals(
            Instant.parse("2026-07-08T07:00:00+08:00"),
            AutomationCalendar.next(schedule, Instant.parse("2026-07-08T06:59:00+08:00"), shanghai),
        )
        assertEquals(
            Instant.parse("2026-07-09T07:00:00+08:00"),
            AutomationCalendar.next(schedule, Instant.parse("2026-07-08T07:00:00+08:00"), shanghai),
        )
        assertEquals(
            Instant.parse("2026-07-09T07:00:00+08:00"),
            AutomationCalendar.next(schedule, Instant.parse("2026-07-08T07:00:15+08:00"), shanghai),
        )
    }

    @Test
    fun monthlyNextClampsToActualMonthEnd() {
        val schedule = monthly("09:00", 31, "UTC")
        assertEquals(
            Instant.parse("2026-02-28T09:00:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-02-27T12:00:00Z"), utc),
        )
        assertEquals(
            Instant.parse("2026-03-31T09:00:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-02-28T09:00:00Z"), utc),
        )
        assertEquals(
            Instant.parse("2026-04-30T09:00:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-04-01T00:00:00Z"), utc),
        )
    }

    @Test
    fun weekdaysNextSkipsWeekend() {
        val schedule = weekdays("09:00", "UTC")
        assertEquals(
            Instant.parse("2026-07-20T09:00:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-07-17T12:00:00Z"), utc),
        )
        assertEquals(
            Instant.parse("2026-07-17T09:00:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-07-17T08:59:00Z"), utc),
        )
    }

    @Test
    fun weeklyNextUsesSortedMultiSelection() {
        val schedule = weekly("09:00", weekdays = listOf(5, 3, 1), timezone = "UTC")
        assertEquals(
            Instant.parse("2026-07-17T09:00:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-07-15T10:00:00Z"), utc),
        )
        assertEquals(
            Instant.parse("2026-07-13T09:00:00Z"),
            AutomationCalendar.next(
                weekly("09:00", weekday = 1, timezone = "UTC"),
                Instant.parse("2026-07-10T10:00:00Z"),
                utc,
            ),
        )
        assertEquals(
            Instant.parse("2026-07-13T09:00:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-07-10T10:00:00Z"), utc),
        )
    }

    @Test
    fun onceNextIsFixedAndDoesNotRevalidateHistory() {
        val schedule = once("2026-08-01", "09:00", "UTC")
        val expected = Instant.parse("2026-08-01T09:00:00Z")
        assertEquals(expected, AutomationCalendar.next(schedule, Instant.parse("2026-07-01T00:00:00Z"), utc))
        assertEquals(expected, AutomationCalendar.next(schedule, Instant.parse("2027-01-01T00:00:00Z"), utc))
    }

    @Test
    fun intervalNextAddsDurationAndUsesHistoricalDefault() {
        assertEquals(
            Instant.parse("2026-07-08T10:45:00Z"),
            AutomationCalendar.next(interval(45), Instant.parse("2026-07-08T10:00:00Z"), utc),
        )
        assertEquals(
            Instant.parse("2026-07-08T10:30:00Z"),
            AutomationCalendar.next(interval(null), Instant.parse("2026-07-08T10:00:00Z"), utc),
        )
    }

    @Test
    fun dstGapShiftsToFirstValidWallMinute() {
        val schedule = daily("02:30").copy(timezone = "America/New_York")
        assertEquals(
            Instant.parse("2026-03-08T07:00:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-03-08T05:00:00Z"), newYork),
        )
    }

    @Test
    fun dstOverlapPicksEarliestInstantAndOnlyOnce() {
        val schedule = daily("01:30").copy(timezone = "America/New_York")
        assertEquals(
            Instant.parse("2026-11-01T05:30:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-11-01T04:00:00Z"), newYork),
        )
        assertEquals(
            Instant.parse("2026-11-02T06:30:00Z"),
            AutomationCalendar.next(schedule, Instant.parse("2026-11-01T05:30:00Z"), newYork),
        )
    }

    @Test
    fun localWallTimeUsesProvidedDeviceZone() {
        val tokyo = ZoneId.of("Asia/Tokyo")
        assertEquals(
            Instant.parse("2026-07-08T07:00:00+09:00"),
            AutomationCalendar.next(daily("07:00"), Instant.parse("2026-07-08T06:00:00+09:00"), tokyo),
        )
    }

    private fun assertInvalid(block: () -> Unit) {
        val failure = assertThrows(DstuException::class.java) { block() }
        assertEquals("AUTOMATION_SCHEDULE_INVALID", failure.error.code)
    }

    private fun daily(time: String): AutomationSchedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = time)

    private fun weekly(time: String, weekday: Int? = null, weekdays: List<Int>? = null, timezone: String? = null): AutomationSchedule =
        AutomationSchedule(
            AutomationScheduleKind.WEEKLY,
            time = time,
            weekday = weekday,
            weekdays = weekdays,
            timezone = timezone,
        )

    private fun weekdays(time: String, timezone: String? = null): AutomationSchedule =
        AutomationSchedule(AutomationScheduleKind.WEEKDAYS, time = time, timezone = timezone)

    private fun monthly(time: String, dayOfMonth: Int?, timezone: String? = null): AutomationSchedule = AutomationSchedule(
        AutomationScheduleKind.MONTHLY,
        time = time,
        dayOfMonth = dayOfMonth,
        timezone = timezone,
    )

    private fun interval(minutes: Int?): AutomationSchedule = AutomationSchedule(AutomationScheduleKind.INTERVAL, intervalMinutes = minutes)

    private fun once(date: String, time: String = "09:00", timezone: String? = null): AutomationSchedule =
        AutomationSchedule(AutomationScheduleKind.ONCE, time = time, date = date, timezone = timezone)

    private companion object {
        val NOW: Instant = Instant.parse("2026-07-08T10:00:00Z")
    }
}
