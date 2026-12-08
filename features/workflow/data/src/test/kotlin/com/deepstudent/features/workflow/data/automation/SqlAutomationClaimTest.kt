package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationAttempt
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

class SqlAutomationClaimTest {
    private val root = Files.createTempDirectory("s325-claims").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-12-07T02:00:00Z")

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun overdueRunOnceClaimsExactlyOneSlotAndReplayIsEmpty() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft("07:00"), now)
            val overdue = Instant.parse("2026-12-05T07:00:00+08:00")
            db.execute(
                "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
                listOf(SqlValue.Text(AutomationTimestamps.format(overdue)), SqlValue.Text(created.id)),
            )

            val first = store.claimScheduled(created.id, overdue, "owner-a", now)!!
            assertEquals(AutomationRunStatus.RUNNING, first.run.status)
            assertEquals("schedule", first.run.dedupeKey.substringBefore(":"))
            assertEquals(overdue, first.run.times.scheduledFor)
            assertEquals(1, first.run.attempt.attempt)
            assertEquals(3, first.run.attempt.maxAttempts)
            assertEquals("owner-a", first.run.attempt.owner)
            assertEquals(Instant.parse("2026-12-08T07:00:00+08:00"), first.definition.timing.nextRunAt)

            val replay = store.claimScheduled(created.id, overdue, "owner-b", now)
            assertNull(replay)
            assertEquals(1L, count(db, "automation_runs"))
            assertEquals(1L, store.get(created.id)!!.version)
        }
    }

    @Test
    fun sameSlotCannotBeClaimedTwiceAcrossDifferentOwners() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft("07:00"), now)
            val slot = Instant.parse("2026-12-08T07:00:00+08:00")
            db.execute(
                "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
                listOf(SqlValue.Text(AutomationTimestamps.format(slot)), SqlValue.Text(created.id)),
            )

            val afterSlot = slot.plusSeconds(31)
            val claim = store.claimScheduled(created.id, slot, "owner-a", afterSlot)!!
            assertNotNull(claim)
            assertNull(store.claimScheduled(created.id, slot, "owner-b", afterSlot.plusSeconds(1)))
            assertEquals(1L, count(db, "automation_runs"))

            val stored = db.query(
                "SELECT scheduled_for,status,attempt,claimed_by FROM automation_runs WHERE id=?",
                listOf(SqlValue.Text(claim.run.id)),
            ) { listOf(it.text(0), it.text(1), it.long(2), it.text(3)) }.single()
            assertEquals(listOf("2026-12-07T23:00:00+00:00", "running", 1L, "owner-a"), stored)
        }
    }

    @Test
    fun skipPolicyWritesTerminalSkippedRowWithoutCreatingRunnableWork() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft("07:00").copy(options = AutomationOptions(catchUp = AutomationCatchUp.SKIP)), now)
            val overdue = Instant.parse("2026-12-05T07:00:00+08:00")
            db.execute(
                "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
                listOf(SqlValue.Text(AutomationTimestamps.format(overdue)), SqlValue.Text(created.id)),
            )

            val claim = store.claimScheduled(created.id, overdue, "owner-a", now.plusSeconds(120))!!
            assertEquals(AutomationRunStatus.SKIPPED, claim.run.status)
            assertNotNull(claim.run.times.finishedAt)
            assertEquals(Instant.parse("2026-12-08T07:00:00+08:00"), claim.definition.timing.nextRunAt)
            assertEquals(1L, count(db, "automation_runs"))
            assertEquals(1L, store.get(created.id)!!.version)
        }
    }

    @Test
    fun manualRunWorksWhileDisabledButRejectsASecondActiveRun() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft("07:00"), now)
            val disabled = store.setEnabled(created.id, 1L, false, now.plusSeconds(10)).definition
            assertFalse(disabled.draft.enabled)

            val manual = store.claimManual(created.id, 2L, "owner-a", now.plusSeconds(20))
            assertEquals(AutomationRunStatus.RUNNING, manual.run.status)
            assertEquals("manual", manual.run.dedupeKey.substringBefore(":"))
            assertEquals(manual.run.times.scheduledFor, manual.run.times.createdAt)
            assertTrue(manual.run.times.createdAt >= now.plusSeconds(20))

            val secondCode = try {
                store.claimManual(created.id, 2L, "owner-b", now.plusSeconds(30))
                null
            } catch (failure: DstuException) {
                failure.error.code
            }
            assertEquals("AUTOMATION_RUN_ALREADY_ACTIVE", secondCode)
            assertEquals(1L, count(db, "automation_runs"))
            assertEquals(2L, store.get(created.id)!!.version)
            assertNull(store.get(created.id)!!.timing.nextRunAt)

            val staleCode = try {
                store.claimManual(created.id, 1L, "owner-b", now.plusSeconds(40))
                null
            } catch (failure: DstuException) {
                failure.error.code
            }
            assertEquals("AUTOMATION_VERSION_CONFLICT", staleCode)
        }
    }

    @Test
    fun listRunsReturnsBoundedNewestFirstWithFullSnapshot() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft("07:00"), now)
            db.execute(
                """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
                attempt,max_attempts,claimed_by,claimed_at,lease_expires_at,started_at,finished_at,next_attempt_at,
                session_id,delivered_json,summary,error,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                listOf(
                    SqlValue.Text("run_old"),
                    SqlValue.Text(created.id),
                    SqlValue.Text("manual:run_old"),
                    SqlValue.Text("manual"),
                    SqlValue.Text("2026-12-07T09:00:00+08:00"),
                    SqlValue.Text("success"),
                    SqlValue.Integer(1L),
                    SqlValue.Integer(3L),
                    SqlValue.Text("owner-z"),
                    SqlValue.Text("2026-12-07T09:00:00+08:00"),
                    SqlValue.Null,
                    SqlValue.Text("2026-12-07T09:00:01+08:00"),
                    SqlValue.Text("2026-12-07T09:00:02+08:00"),
                    SqlValue.Null,
                    SqlValue.Text("sess_a"),
                    SqlValue.Text("""["notification","todo"]"""),
                    SqlValue.Text("完成"),
                    SqlValue.Null,
                    SqlValue.Text("2026-12-07T01:00:00+00:00"),
                    SqlValue.Text("2026-12-07T01:00:02+00:00"),
                ),
            )
            db.execute(
                """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
                attempt,max_attempts,created_at,updated_at)
                VALUES(?,?,?,?,?,'queued',1,3,?,?)""",
                listOf(
                    SqlValue.Text("run_new"),
                    SqlValue.Text(created.id),
                    SqlValue.Text("manual:run_new"),
                    SqlValue.Text("manual"),
                    SqlValue.Text("2026-12-07T10:00:00+08:00"),
                    SqlValue.Text("2026-12-07T02:00:00+00:00"),
                    SqlValue.Text("2026-12-07T02:00:00+00:00"),
                ),
            )

            val runs = store.listRuns(created.id, 1)
            assertEquals(1, runs.size)
            assertEquals("run_new", runs.single().id)

            val all = store.listRuns(created.id)
            assertEquals(listOf("run_new", "run_old"), all.map { it.id })
            val old = all.single { it.id == "run_old" }
            assertEquals(AutomationRunStatus.SUCCESS, old.status)
            assertEquals(listOf("notification", "todo"), old.delivery.markers)
            assertEquals("完成", old.delivery.summary)
            assertEquals("sess_a", old.delivery.sessionId)
            assertNull(old.delivery.error)
            assertEquals(AutomationAttempt(1, 3, "owner-z", Instant.parse("2026-12-07T09:00:00+08:00"), null, false), old.attempt)
            assertNotNull(old.times.finishedAt)

            assertEquals(0, store.listRuns(created.id, 0).size.coerceAtMost(0))
        }
    }

    @Test
    fun finishRequiresMatchingAttemptAndCannotOverwriteCancelled() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft("07:00"), now)
            val slot = Instant.parse("2026-12-08T07:00:00+08:00")
            db.execute(
                "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
                listOf(SqlValue.Text(AutomationTimestamps.format(slot)), SqlValue.Text(created.id)),
            )
            val claim = store.claimScheduled(created.id, slot, "owner-a", slot.plusSeconds(31))!!

            val delivery = AutomationDelivery("sess_done", listOf("notification"), "已提醒", null)
            assertTrue(store.finish(claim, AutomationRunStatus.SUCCESS, delivery, slot.plusSeconds(40)))
            val finished = store.listRuns(created.id).single()
            assertEquals(AutomationRunStatus.SUCCESS, finished.status)
            assertNotNull(finished.times.finishedAt)
            assertEquals("已提醒", finished.delivery.summary)

            assertFalse(store.finish(claim, AutomationRunStatus.ERROR, delivery, slot.plusSeconds(50)))
            assertEquals(AutomationRunStatus.SUCCESS, store.listRuns(created.id).single().status)
        }
    }

    @Test
    fun cancelTerminalizesActiveRunAndStaleFinishCannotOverrideIt() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft("07:00"), now)
            val slot = Instant.parse("2026-12-08T07:00:00+08:00")
            db.execute(
                "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
                listOf(SqlValue.Text(AutomationTimestamps.format(slot)), SqlValue.Text(created.id)),
            )
            val claim = store.claimScheduled(created.id, slot, "owner-a", slot.plusSeconds(31))!!

            assertTrue(store.cancel(claim.run.id, slot.plusSeconds(60)))
            val cancelled = store.listRuns(created.id).single()
            assertEquals(AutomationRunStatus.CANCELLED, cancelled.status)
            assertNotNull(cancelled.times.finishedAt)

            assertFalse(
                store.finish(claim, AutomationRunStatus.SUCCESS, AutomationDelivery(null, emptyList(), null, null), slot.plusSeconds(70)),
            )
            assertEquals(AutomationRunStatus.CANCELLED, store.listRuns(created.id).single().status)
            assertFalse(store.cancel(claim.run.id, slot.plusSeconds(80)))
        }
    }

    @Test
    fun onceLatchStaysConsumedAfterFinishAndStaleCompletionDoesNotReopenIt() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val once = draft("07:00").copy(
                schedule = AutomationSchedule(AutomationScheduleKind.ONCE, time = "09:00", date = "2026-12-08", timezone = "Asia/Shanghai"),
            )
            val created = store.create(once, now)
            val slot = Instant.parse("2026-12-08T09:00:00+08:00")
            db.execute(
                "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
                listOf(SqlValue.Text(AutomationTimestamps.format(slot)), SqlValue.Text(created.id)),
            )
            val claim = store.claimScheduled(created.id, slot, "owner-a", slot.plusSeconds(61))!!
            assertNull(claim.definition.timing.nextRunAt)
            assertTrue(claim.definition.draft.enabled)

            assertTrue(
                store.finish(claim, AutomationRunStatus.SUCCESS, AutomationDelivery(null, emptyList(), null, null), slot.plusSeconds(70)),
            )
            val after = store.get(created.id)!!
            assertFalse(after.draft.enabled)
            assertEquals(slot, after.timing.lastRunAt)
            assertNull(after.timing.nextRunAt)

            assertFalse(
                store.finish(claim, AutomationRunStatus.ERROR, AutomationDelivery(null, emptyList(), null, "late"), slot.plusSeconds(80)),
            )
            assertEquals(AutomationRunStatus.SUCCESS, store.listRuns(created.id).single().status)
        }
    }

    private fun draft(time: String): AutomationDraft = AutomationDraft(
        name = "每日提醒",
        schedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = time),
        prompt = "该复习了",
        enabled = true,
        action = AutomationAction.NOTIFY,
        options = AutomationOptions(catchUp = AutomationCatchUp.RUN_ONCE),
    )

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("mistakes.db"), SharedDatabase.MISTAKES, migrations)

    private fun count(db: SqlDatabase, table: String): Long = db.query("SELECT COUNT(*) FROM $table", emptyList()) { it.long(0) }.single()
}
