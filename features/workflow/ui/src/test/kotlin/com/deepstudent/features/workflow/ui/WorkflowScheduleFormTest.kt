package com.deepstudent.features.workflow.ui

import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.WorkflowPlan
import com.deepstudent.features.workflow.api.WorkflowPlanDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowScheduleFormTest {
    @Test
    fun eachKindMapsOnlyItsOwnFields() {
        val weekly = scheduleOf(AutomationScheduleKind.WEEKLY, "09:00", "1", "15", "30", "2026-12-09", "Asia/Shanghai")
        assertEquals("09:00", weekly.time)
        assertEquals(1, weekly.weekday)
        assertNull(weekly.dayOfMonth)
        assertNull(weekly.intervalMinutes)
        assertNull(weekly.date)
        assertEquals("Asia/Shanghai", weekly.timezone)

        val monthly = scheduleOf(AutomationScheduleKind.MONTHLY, "08:30", "3", "15", "45", "2026-12-09", "")
        assertEquals("08:30", monthly.time)
        assertNull(monthly.weekday)
        assertEquals(15, monthly.dayOfMonth)
        assertNull(monthly.intervalMinutes)
        assertNull(monthly.date)
        assertNull(monthly.timezone)

        val interval = scheduleOf(AutomationScheduleKind.INTERVAL, "09:00", "1", "15", "30", "", "Asia/Shanghai")
        assertEquals("", interval.time)
        assertNull(interval.timezone)
        assertEquals(30, interval.intervalMinutes)
        assertNull(interval.weekday)
        assertNull(interval.dayOfMonth)

        val once = scheduleOf(AutomationScheduleKind.ONCE, "09:00", "1", "15", "30", "2026-12-09", "")
        assertEquals("09:00", once.time)
        assertEquals("2026-12-09", once.date)
        assertNull(once.weekday)
        assertNull(once.dayOfMonth)
        assertNull(once.intervalMinutes)
    }

    @Test
    fun invalidNumbersAreNotSilentlyDefaulted() {
        val weekly = scheduleOf(AutomationScheduleKind.WEEKLY, "09:00", "abc", "", "", "", "")
        assertNull(weekly.weekday)

        val interval = scheduleOf(AutomationScheduleKind.INTERVAL, "", "", "", "nope", "", "")
        assertNull(interval.intervalMinutes)

        val daily = scheduleOf(AutomationScheduleKind.DAILY, "07:15", "9", "31", "5", "2026-01-01", "")
        assertEquals("07:15", daily.time)
        assertNull(daily.weekday)
        assertNull(daily.dayOfMonth)
        assertNull(daily.intervalMinutes)
        assertNull(daily.date)
    }

    @Test
    fun creationUsesOnlyUnoccupiedScheduleTriggers() {
        val plans = listOf(plan("p1", "schedule-a"))
        assertEquals(listOf("schedule-b"), unoccupiedTriggerIds(listOf("schedule-a", "schedule-b"), plans))
        assertTrue(unoccupiedTriggerIds(listOf("schedule-a"), plans).isEmpty())
    }

    private fun scheduleOf(
        kind: AutomationScheduleKind,
        time: String,
        weekday: String,
        dayOfMonth: String,
        intervalMinutes: String,
        date: String,
        timezone: String,
    ) = PlanForm(
        fields = PlanFields(
            kind = kind,
            time = time,
            weekday = weekday,
            dayOfMonth = dayOfMonth,
            intervalMinutes = intervalMinutes,
            date = date,
            timezone = timezone,
        ),
    ).toSchedule()

    private fun plan(id: String, triggerId: String) = WorkflowPlan(
        id = id,
        revision = 1,
        draft = WorkflowPlanDraft(
            workflowId = "wf",
            triggerId = triggerId,
            schedule = com.deepstudent.features.workflow.api.AutomationSchedule(kind = AutomationScheduleKind.DAILY, time = "09:00"),
            catchUp = com.deepstudent.features.workflow.api.AutomationCatchUp.RUN_ONCE,
            enabled = false,
        ),
        nextAt = null,
        lastAt = null,
    )
}
