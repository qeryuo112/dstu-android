package com.deepstudent.app.scheduling.automation

import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ReminderDispatch
import com.deepstudent.platform.background.scheduling.ReminderFire
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class S325AutomationNotifyTest {
    private val root = Files.createTempDirectory("s325-notify").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val zone = ZoneId.of("Asia/Shanghai")
    private val clock = MutableClock(Instant.parse("2026-12-08T01:04:00Z"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun cleanup() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun refusedNotificationKeepsTodoOnlyAndRetriesTheSameRun() = runBlocking {
        open().use { mistakes ->
            openVfs().use { vfs ->
                val shown = AtomicInteger()
                var allow = false
                val sink = AutomationNotificationSink { _, _ ->
                    shown.incrementAndGet()
                    allow
                }
                val actions = notifyActions(vfs, sink)
                val schedules = scheduler(mistakes, actions, "owner-a")
                val created = schedules.create(onceDraft())
                val slot = created.timing.nextRunAt!!
                clock.now = slot.plusSeconds(1)

                assertEquals(ScheduledWorkOutcome.Retry, schedules.runWorker(wakeRequest(schedules, created.id, slot)))
                val run = schedules.listRuns(created.id).single()
                assertEquals(AutomationRunStatus.RETRYING, run.status)
                assertEquals(listOf(NOTIFICATION_ORDER.first()), run.delivery.markers)
                assertEquals(1L, todoCount(vfs))
                assertEquals(clock.now.plusSeconds(60), run.times.nextAttemptAt)

                allow = true
                clock.now = run.times.nextAttemptAt!!
                assertEquals(ScheduledWorkOutcome.Done, schedules.runWorker(wakeRequest(schedules, created.id, slot)))
                assertEquals(AutomationRunStatus.RETRYING, schedules.listRuns(created.id).single().status)

                val retryWake = schedules.listRuns(created.id).single().times.nextAttemptAt!!
                assertEquals(ScheduledWorkOutcome.Done, schedules.runWorker(wakeRequest(schedules, created.id, retryWake)))
                val settled = schedules.listRuns(created.id).single()
                assertEquals(run.id, settled.id)
                assertEquals(AutomationRunStatus.SUCCESS, settled.status)
                assertEquals(NOTIFICATION_ORDER, settled.delivery.markers)
                assertEquals(1L, todoCount(vfs))
                assertEquals(1L, receiptCount(vfs))
                assertEquals(1, todoItems(vfs))
                assertEquals(true, shown.get() >= 2)
                assertEquals(1L, count(mistakes, "automation_runs"))
            }
        }
    }

    @Test
    fun coldOwnerRecoversInterruptedRunWithoutReplayingActions() = runBlocking {
        open().use { mistakes ->
            openVfs().use { vfs ->
                val calls = AtomicInteger()
                val actions = AutomationActionPort {
                    calls.incrementAndGet()
                    AutomationActionOutcome(AutomationRunStatus.SUCCESS, AutomationDelivery(null, emptyList(), "x", null))
                }
                val oldOwner = scheduler(mistakes, actions, "owner-old")
                val created = oldOwner.create(onceDraft())
                val slot = created.timing.nextRunAt!!
                clock.now = slot.plusSeconds(1)
                insertInterrupted(mistakes, created.id, slot)
                mistakes.execute(
                    "UPDATE automation_definitions SET last_run_at=?,next_run_at=NULL WHERE id=?",
                    listOf(SqlValue.Text(stamp(slot)), SqlValue.Text(created.id)),
                )
                val before = calls.get()

                val cold = scheduler(mistakes, actions, "owner-cold")
                assertEquals(1, cold.recoverInterrupted())
                assertEquals(before, calls.get())
                val recovered = cold.listRuns(created.id).single()
                assertEquals(AutomationRunStatus.ERROR, recovered.status)
                assertEquals("AUTOMATION_INTERRUPTED", recovered.delivery.error)
                assertEquals(listOf("notification_pending"), recovered.delivery.markers)
                assertEquals(0L, todoCount(vfs))

                cold.replanAll()
                assertEquals(ScheduledWorkOutcome.Done, cold.runWorker(wakeRequest(cold, created.id, slot)))
                assertEquals(before, calls.get())
                assertEquals(1L, count(mistakes, "automation_runs"))
                assertTrue(cold.list().single().id == created.id)
            }
        }
    }

    private inner class Fixture(val db: SqlDatabase, val port: AutomationActionPort, val owner: String) {
        private lateinit var lateinitSchedules: MainAutomationSchedules
        val wakeups: RecordingWakeup = RecordingWakeup { id: ScheduleId -> lateinitSchedules.definitionFor(id) }
        init {
            lateinitSchedules = MainAutomationSchedules(
                SqlAutomationStore({ db }, { zone }),
                wakeups,
                port,
                WallClock { clock.now },
                { zone },
                owner,
                scope,
            )
        }
        val schedules: MainAutomationSchedules get() = lateinitSchedules
    }

    private fun scheduler(db: SqlDatabase, actions: AutomationActionPort, owner: String): MainAutomationSchedules =
        Fixture(db, actions, owner).schedules

    private fun notifyActions(vfs: SqlDatabase, sink: AutomationNotificationSink): AutomationActionPort =
        notifyOnly(NoopLogger, { vfs }, sink)

    private fun onceDraft(): AutomationDraft = AutomationDraft(
        name = "唯一提醒名",
        schedule = AutomationSchedule(
            AutomationScheduleKind.ONCE,
            time = "09:05",
            date = "2026-12-08",
            timezone = "Asia/Shanghai",
        ),
        prompt = "合成通知正文",
        enabled = true,
        action = AutomationAction.NOTIFY,
        options = AutomationOptions(),
    )

    private fun wakeRequest(schedules: MainAutomationSchedules, id: String, slot: Instant): ScheduledWorkRequest {
        val scheduleId = schedules.scheduleId(id)
        return ScheduledWorkRequest(scheduleId, OccurrenceNo.positive(slot.toEpochMilli()))
    }

    private fun insertInterrupted(db: SqlDatabase, automationId: String, slot: Instant) {
        db.execute(
            """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
            attempt,max_attempts,claimed_by,claimed_at,lease_expires_at,started_at,delivered_json,created_at,updated_at)
            VALUES(?,?,?,?,?,'running',1,3,'owner-old',?,?,?,'["notification_pending"]',?,?)""",
            listOf(
                SqlValue.Text("run_interrupted"),
                SqlValue.Text(automationId),
                SqlValue.Text("schedule:$automationId:$slot"),
                SqlValue.Text("schedule"),
                SqlValue.Text(stamp(slot)),
                SqlValue.Text(stamp(clock.now)),
                SqlValue.Text(stamp(clock.now.plusSeconds(600))),
                SqlValue.Text(stamp(clock.now)),
                SqlValue.Text(stamp(clock.now)),
                SqlValue.Text(stamp(clock.now)),
            ),
        )
    }

    private fun stamp(value: Instant): String = java.time.format.DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(value)

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("mistakes.db"), SharedDatabase.MISTAKES, migrations)

    private fun openVfs(): SqlDatabase = DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, migrations)

    private fun todoCount(db: SqlDatabase): Long = count(db, "todo_items")

    private fun receiptCount(db: SqlDatabase): Long = count(db, "automation_todo_deliveries")

    private fun todoItems(db: SqlDatabase): Long = count(db, "todo_items")

    private fun count(db: SqlDatabase, table: String): Long = db.query("SELECT COUNT(*) FROM $table", emptyList()) { it.long(0) }.single()

    private class MutableClock(var now: Instant) : WallClock {
        override fun now(): Instant = now
    }

    private class Wakeup(val scheduleId: ScheduleId, val occurrence: OccurrenceNo, val at: Instant, val definitionId: String)

    private class RecordingWakeup(private val resolve: suspend (ScheduleId) -> String?) : AutomationWakeupPort {
        val entries = CopyOnWriteArrayList<Wakeup>()
        val cancelledAll = CopyOnWriteArrayList<ScheduleId>()

        override suspend fun enqueue(id: ScheduleId, occurrence: OccurrenceNo, at: Instant) {
            entries += Wakeup(id, occurrence, at, resolve(id) ?: "")
        }

        override suspend fun cancelAll(id: ScheduleId) {
            cancelledAll += id
        }
    }

    private companion object {
        val NOTIFICATION_ORDER = listOf("todo", "notification")
    }
}
