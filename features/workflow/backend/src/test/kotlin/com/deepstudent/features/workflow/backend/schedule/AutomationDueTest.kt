package com.deepstudent.features.workflow.backend.schedule

import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class AutomationDueTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")

    @Test
    fun beforeTheSlotNothingRuns() {
        val plan = plan(AutomationCatchUp.RUN_ONCE, "2026-07-08T07:00:00+08:00", "2026-07-08T06:59:00+08:00")
        assertTrue(plan.slots.isEmpty())
        assertEquals(Instant.parse("2026-07-08T07:00:00+08:00"), plan.next)
    }

    @Test
    fun firstTickAfterSevenRunsTheSameSlotOnceAndAdvancesToTomorrow() {
        val plan = plan(AutomationCatchUp.RUN_ONCE, "2026-07-08T07:00:00+08:00", "2026-07-08T07:00:15+08:00")
        assertEquals(listOf(slot("2026-07-08T07:00:00+08:00", AutomationDisposition.RUN)), plan.slots)
        assertEquals(Instant.parse("2026-07-09T07:00:00+08:00"), plan.next)
    }

    @Test
    fun runOnceAfterThreeMissedDaysRunsTheOldestSlotAndReturnsToTomorrow() {
        val plan = plan(AutomationCatchUp.RUN_ONCE, "2026-07-05T07:00:00+08:00", "2026-07-08T09:30:00+08:00")
        assertEquals(listOf(slot("2026-07-05T07:00:00+08:00", AutomationDisposition.RUN)), plan.slots)
        assertEquals(Instant.parse("2026-07-09T07:00:00+08:00"), plan.next)
    }

    @Test
    fun skipPolicyAfterThreeMissedDaysEmitsOneSkipAndDoesNotTrigger() {
        val plan = plan(AutomationCatchUp.SKIP, "2026-07-05T07:00:00+08:00", "2026-07-08T09:30:00+08:00")
        assertEquals(listOf(slot("2026-07-05T07:00:00+08:00", AutomationDisposition.SKIP)), plan.slots)
        assertEquals(Instant.parse("2026-07-09T07:00:00+08:00"), plan.next)
    }

    @Test
    fun skipThresholdIsStrictlyThirtySeconds() {
        val onTime = plan(AutomationCatchUp.SKIP, "2026-07-08T07:00:00+08:00", "2026-07-08T07:00:30+08:00")
        assertEquals(listOf(slot("2026-07-08T07:00:00+08:00", AutomationDisposition.RUN)), onTime.slots)

        val late = plan(AutomationCatchUp.SKIP, "2026-07-08T07:00:00+08:00", "2026-07-08T07:00:30.001+08:00")
        assertEquals(listOf(slot("2026-07-08T07:00:00+08:00", AutomationDisposition.SKIP)), late.slots)
        assertEquals(Instant.parse("2026-07-09T07:00:00+08:00"), late.next)
    }

    @Test
    fun catchUpAllKeepsOnlyFiveSlotsPerBatchAndLeavesTheSixthAsNext() {
        val start = Instant.parse("2026-07-05T07:00:00+08:00")
        val now = Instant.parse("2026-07-08T09:30:00+08:00")
        val first = AutomationDue.plan(interval(30), AutomationCatchUp.CATCH_UP_ALL, start, now, shanghai)
        assertEquals(5, first.slots.size)
        assertEquals(
            listOf(
                slot("2026-07-05T07:00:00+08:00", AutomationDisposition.RUN),
                slot("2026-07-05T07:30:00+08:00", AutomationDisposition.RUN),
                slot("2026-07-05T08:00:00+08:00", AutomationDisposition.RUN),
                slot("2026-07-05T08:30:00+08:00", AutomationDisposition.RUN),
                slot("2026-07-05T09:00:00+08:00", AutomationDisposition.RUN),
            ),
            first.slots,
        )
        assertEquals(Instant.parse("2026-07-05T09:30:00+08:00"), first.next)

        val second = AutomationDue.plan(interval(30), AutomationCatchUp.CATCH_UP_ALL, first.next, now, shanghai)
        assertEquals(5, second.slots.size)
        assertEquals(Instant.parse("2026-07-05T09:30:00+08:00"), second.slots.first().instant)
        assertEquals(Instant.parse("2026-07-05T12:00:00+08:00"), second.next)
    }

    @Test
    fun catchUpAllDailyListsEveryMissedDayAcrossThreeDays() {
        val plan = plan(AutomationCatchUp.CATCH_UP_ALL, "2026-07-05T07:00:00+08:00", "2026-07-08T09:30:00+08:00")
        assertEquals(
            listOf(
                slot("2026-07-05T07:00:00+08:00", AutomationDisposition.RUN),
                slot("2026-07-06T07:00:00+08:00", AutomationDisposition.RUN),
                slot("2026-07-07T07:00:00+08:00", AutomationDisposition.RUN),
                slot("2026-07-08T07:00:00+08:00", AutomationDisposition.RUN),
            ),
            plan.slots,
        )
        assertEquals(Instant.parse("2026-07-09T07:00:00+08:00"), plan.next)
    }

    @Test
    fun onceMatchingSlotRunsOnceAndClearsCursor() {
        val schedule = once("2026-08-01T09:00:00Z")
        val plan = AutomationDue.plan(
            schedule,
            AutomationCatchUp.RUN_ONCE,
            Instant.parse("2026-08-01T09:00:00Z"),
            Instant.parse("2026-08-01T09:00:15Z"),
            shanghai,
        )
        assertEquals(listOf(slot("2026-08-01T09:00:00Z", AutomationDisposition.RUN)), plan.slots)
        assertNull(plan.next)
    }

    @Test
    fun onceSkipAfterGraceMarksSkipAndClearsCursor() {
        val schedule = once("2026-08-01T09:00:00Z")
        val plan = AutomationDue.plan(
            schedule,
            AutomationCatchUp.SKIP,
            Instant.parse("2026-08-01T09:00:00Z"),
            Instant.parse("2026-08-01T09:01:00Z"),
            shanghai,
        )
        assertEquals(listOf(slot("2026-08-01T09:00:00Z", AutomationDisposition.SKIP)), plan.slots)
        assertNull(plan.next)
    }

    @Test
    fun nullCursorMeansDataLayerHasNotInitializedAnything() {
        val plan = AutomationDue.plan(daily("07:00"), AutomationCatchUp.RUN_ONCE, null, NOW, shanghai)
        assertTrue(plan.slots.isEmpty())
        assertNull(plan.next)
    }

    @Test
    fun futureCursorIsNotExecuted() {
        val future = Instant.parse("2026-07-09T07:00:00+08:00")
        val plan = AutomationDue.plan(daily("07:00"), AutomationCatchUp.CATCH_UP_ALL, future, NOW, shanghai)
        assertTrue(plan.slots.isEmpty())
        assertEquals(future, plan.next)
    }

    @Test
    fun intervalRunOnceAdvancesFromNowNotFromTheMissedSlot() {
        val plan = AutomationDue.plan(
            interval(30),
            AutomationCatchUp.RUN_ONCE,
            Instant.parse("2026-07-08T08:00:00+08:00"),
            Instant.parse("2026-07-08T09:30:00+08:00"),
            shanghai,
        )
        assertEquals(listOf(slot("2026-07-08T08:00:00+08:00", AutomationDisposition.RUN)), plan.slots)
        assertEquals(Instant.parse("2026-07-08T10:00:00+08:00"), plan.next)
    }

    @Test
    fun onceAlreadyConsumedCursorIsNotReplayed() {
        val schedule = once("2026-08-01T09:00:00Z")
        val plan = AutomationDue.plan(
            schedule,
            AutomationCatchUp.RUN_ONCE,
            Instant.parse("2026-08-01T09:00:00.001Z"),
            Instant.parse("2026-08-02T00:00:00Z"),
            shanghai,
        )
        assertTrue(plan.slots.isEmpty())
        assertNull(plan.next)
    }

    private fun plan(catchUp: AutomationCatchUp, cursor: String, now: String): AutomationDuePlan =
        AutomationDue.plan(daily("07:00"), catchUp, Instant.parse(cursor), Instant.parse(now), shanghai)

    private fun slot(value: String, disposition: AutomationDisposition): AutomationSlot = AutomationSlot(Instant.parse(value), disposition)

    private fun daily(time: String): AutomationSchedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = time)

    private fun interval(minutes: Int): AutomationSchedule = AutomationSchedule(AutomationScheduleKind.INTERVAL, intervalMinutes = minutes)

    private fun once(value: String): AutomationSchedule =
        AutomationSchedule(AutomationScheduleKind.ONCE, time = "09:00", date = value.substring(0, 10), timezone = "UTC")

    private companion object {
        val NOW: Instant = Instant.parse("2026-07-08T10:00:00+08:00")
    }
}
