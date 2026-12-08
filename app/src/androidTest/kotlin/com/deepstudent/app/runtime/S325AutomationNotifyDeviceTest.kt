package com.deepstudent.app.runtime

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.automationSchedules
import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Real Worker wake-up through the production host: creates an enabled notify ONCE plan, lets the
 * platform fire it, and replays the old token. The reviewer runs this on the isolated dev package;
 * it never calls the worker or replan directly as the positive path.
 */
class S325AutomationNotifyDeviceTest {
    @Test(timeout = 180_000)
    fun enabledOnceNotifyPostsNotificationTodoOnceAndReplayAddsNothing() = runBlocking {
        val fixture = ScheduledDeviceFixture()
        check(fixture.app.packageName == "com.deepstudent.app.s2device") {
            "device test must run on the isolated dev package"
        }
        if (Build.VERSION.SDK_INT >= 33) {
            fixture.instrumentation.uiAutomation.grantRuntimePermission(
                fixture.app.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        val app: DstuApplication = fixture.app
        val zone = ZoneId.systemDefault()
        val minute = ZonedDateTime.now(zone).withSecond(0).withNano(0).plusMinutes(1)
        val name = "S325 合成提醒 " + minute.toLocalTime()
        val schedules = app.automationSchedules()
        val created = schedules.create(
            AutomationDraft(
                name = name,
                schedule = AutomationSchedule(
                    AutomationScheduleKind.ONCE,
                    time = String.format("%02d:%02d", minute.hour, minute.minute),
                    date = minute.toLocalDate().toString(),
                    timezone = zone.id,
                ),
                prompt = "S325 合成通知正文",
                enabled = true,
                action = AutomationAction.NOTIFY,
                options = AutomationOptions(catchUp = AutomationCatchUp.RUN_ONCE),
            ),
        )
        val slot = checkNotNull(created.timing.nextRunAt)
        val vfs = app.storage().databaseForSync()
        val manager = app.getSystemService(NotificationManager::class.java)
        try {
            val settled = awaitRun(schedules, created.id) { runs -> runs.any { it.status.name == "SUCCESS" } }
            val run = settled.single()
            assertEquals(setOf("notification", "todo"), run.delivery.markers.toSet())
            val tag = "reminder:a325." + Digests.sha256HexUtf8(run.id) + ":1"
            manager.awaitNotification(tag)
            assertEquals(name, manager.notice(tag).notification.extras.getString("android.title"))
            assertEquals(1L, count(vfs, "todo_items"))
            assertEquals(1L, count(vfs, "automation_todo_deliveries"))
            val after = schedules.list().single { it.id == created.id }
            assertEquals(false, after.draft.enabled)
            assertEquals(null, after.timing.nextRunAt)

            app.runScheduledWork(ScheduledWorkRequest(schedules.scheduleId(created.id), OccurrenceNo.positive(slot.toEpochMilli())))
            delay(1_000)
            assertEquals(1, schedules.listRuns(created.id).size)
            assertEquals(1L, count(vfs, "todo_items"))
            assertEquals(1L, count(vfs, "automation_todo_deliveries"))
            assertEquals(1, manager.activeNotifications.count { it.tag == tag })
            assertEquals(name, manager.notice(tag).notification.extras.getString("android.title"))
        } finally {
            runCatching { schedules.list().singleOrNull { it.id == created.id }?.let { schedules.delete(it.id, it.version) } }
        }
    }

    private suspend fun awaitRun(
        schedules: com.deepstudent.app.scheduling.automation.MainAutomationSchedules,
        id: String,
        predicate: (List<AutomationRun>) -> Boolean,
    ): List<AutomationRun> {
        val deadline = System.currentTimeMillis() + 150_000
        while (System.currentTimeMillis() < deadline) {
            val runs = schedules.listRuns(id)
            if (predicate(runs)) return runs
            delay(500)
        }
        error("automation run did not settle")
    }

    private fun count(db: SqlDatabase, table: String): Long = db.query("SELECT COUNT(*) FROM $table", emptyList()) { it.long(0) }.single()

    /** The worker settles before the assistant's turn ends; poll for the exact posted tag only. */
    private suspend fun NotificationManager.awaitNotification(tag: String) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (activeNotifications.any { it.tag == tag }) return
            delay(100)
        }
        error("notification $tag was not published")
    }

    private fun NotificationManager.notice(tag: String) = activeNotifications.single { it.tag == tag }
}
