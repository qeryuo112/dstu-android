package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationAgent
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.api.AutomationTrigger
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
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

class AutomationLedgerB2Test {
    private val root = Files.createTempDirectory("s325-ledger-b2").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-12-08T02:00:00Z")

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun catchUpAllAdvancesToTheNextOriginalSlotWithoutSkipping() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(
                draft(
                    schedule = AutomationSchedule(AutomationScheduleKind.INTERVAL, intervalMinutes = 30),
                    catchUp = AutomationCatchUp.CATCH_UP_ALL,
                ),
                now,
            )
            val start = now.minusSeconds(150 * 60)
            setNextRun(db, created.id, start)

            val scheduled = mutableListOf<Instant>()
            var expected = start
            repeat(6) {
                val claim = store.claimScheduled(created.id, expected, "owner-a", now)!!
                scheduled += claim.run.times.scheduledFor
                assertEquals(expected, claim.run.times.scheduledFor)
                assertTrue(store.finish(claim, AutomationRunStatus.SUCCESS, delivery(), now))
                expected = expected.plusSeconds(30 * 60)
            }
            assertEquals(
                (0 until 6).map { start.plusSeconds(it * 30L * 60L) },
                scheduled,
            )
            assertEquals(expected, store.get(created.id)!!.timing.nextRunAt)
            val rows = store.listRuns(created.id, 50)
            assertEquals(6, rows.size)
            assertEquals(6, rows.map { it.times.scheduledFor }.distinct().size)
        }
    }

    @Test
    fun skippedOnceIsLatchedDisabledWithLastRunAtTheSlot() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val slot = Instant.parse("2026-12-08T09:00:00+08:00")
            val created = store.create(
                draft(schedule = onceSchedule("2026-12-09"), catchUp = AutomationCatchUp.SKIP),
                now,
            )
            setNextRun(db, created.id, slot)
            val claim = store.claimScheduled(created.id, slot, "owner-a", slot.plusSeconds(61))!!
            assertEquals(AutomationRunStatus.SKIPPED, claim.run.status)

            val after = store.get(created.id)!!
            assertFalse(after.draft.enabled)
            assertNull(after.timing.nextRunAt)
            assertEquals(slot, after.timing.lastRunAt)
            assertEquals(0L, enabledRaw(db, created.id))
        }
    }

    @Test
    fun cancelledOnceIsLatchedDisabledAndImportedEmptyOnceIsNot() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val slot = Instant.parse("2026-12-08T09:00:00+08:00")
            val created = store.create(draft(schedule = onceSchedule("2026-12-09")), now)
            setNextRun(db, created.id, slot)
            val claim = store.claimScheduled(created.id, slot, "owner-a", slot.plusSeconds(5))!!
            assertTrue(store.cancel(claim.run.id, slot.plusSeconds(10)))
            val after = store.get(created.id)!!
            assertFalse(after.draft.enabled)
            assertNull(after.timing.nextRunAt)
            assertEquals(slot, after.timing.lastRunAt)

            insertImportedOnce(
                db,
                "auto_imported_once",
                """{"kind":"once","time":"09:00","date":"2026-12-08","timezone":"Asia/Shanghai"}""",
            )
            insertRun(db, "run_imported", "auto_imported_once", "running", "owner-x", slot)
            assertTrue(store.cancel("run_imported", slot.plusSeconds(20)))
            assertEquals(1L, enabledRaw(db, "auto_imported_once"))
            assertNull(store.get("auto_imported_once")!!.timing.lastRunAt)
        }
    }

    @Test
    fun finishRejectsDifferentOwnerAndCannotRewriteTerminalContent() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft(), now)
            setNextRun(db, created.id, now.minusSeconds(60))
            val claim = store.claimScheduled(created.id, now.minusSeconds(60), "owner-a", now)!!
            val forged = claim.copy(run = claim.run.copy(attempt = claim.run.attempt.copy(owner = "owner-b")))
            assertFalse(store.finish(forged, AutomationRunStatus.SUCCESS, delivery(summary = "伪造"), now))

            assertTrue(store.finish(claim, AutomationRunStatus.SUCCESS, delivery(summary = "第一次"), now))
            assertFalse(store.finish(claim, AutomationRunStatus.ERROR, delivery(summary = "重写"), now.plusSeconds(5)))
            val stored = store.listRuns(created.id).single()
            assertEquals(AutomationRunStatus.SUCCESS, stored.status)
            assertEquals("第一次", stored.delivery.summary)
        }
    }

    @Test
    fun manualRunsCarryRetryRequestedWhileScheduledDoNot() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft(), now)
            val manual = store.claimManual(created.id, 1L, "owner-a", now)
            assertEquals(1L, retryRequestedRaw(db, manual.run.id))
            assertTrue(store.cancel(manual.run.id, now.plusSeconds(1)))

            setNextRun(db, created.id, now.minusSeconds(60))
            val scheduled = store.claimScheduled(created.id, now.minusSeconds(60), "owner-b", now)!!
            assertEquals(0L, retryRequestedRaw(db, scheduled.run.id))
        }
    }

    @Test
    fun errorSchedulesBackoffThenReclaimsSameRunAndExhaustsToTerminal() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(
                draft(
                    schedule = AutomationSchedule(AutomationScheduleKind.INTERVAL, intervalMinutes = 30),
                    options = AutomationOptions(catchUp = AutomationCatchUp.RUN_ONCE, maxRetries = 2, retryBackoffSeconds = 60),
                ),
                now,
            )
            setNextRun(db, created.id, now.minusSeconds(1))
            val first = store.claimScheduled(created.id, now.minusSeconds(1), "owner-a", now)!!
            assertTrue(store.retryOrFinish(first, AutomationRunStatus.ERROR, delivery(error = "boom-1"), now))
            val retrying = store.listRuns(created.id).single()
            assertEquals(AutomationRunStatus.RETRYING, retrying.status)
            assertEquals(now.plusSeconds(60), retrying.times.nextAttemptAt)
            assertNull(retrying.times.finishedAt)

            assertNull(store.claimRetry(first.run.id, "owner-b", now.plusSeconds(59)))
            val second = store.claimRetry(first.run.id, "owner-b", now.plusSeconds(60))!!
            assertEquals(first.run.id, second.run.id)
            assertEquals(2, second.run.attempt.attempt)
            assertEquals("owner-b", second.run.attempt.owner)
            assertEquals(AutomationTrigger.RETRY, second.run.trigger)
            assertFalse(store.finish(first, AutomationRunStatus.SUCCESS, delivery(), now.plusSeconds(61)))

            assertTrue(store.retryOrFinish(second, AutomationRunStatus.TIMEOUT, delivery(error = "boom-2"), now.plusSeconds(120)))
            assertEquals(now.plusSeconds(120 + 120), store.listRuns(created.id).single().times.nextAttemptAt)
            val third = store.claimRetry(first.run.id, "owner-c", now.plusSeconds(240))!!
            assertEquals(3, third.run.attempt.attempt)
            assertTrue(store.retryOrFinish(third, AutomationRunStatus.ERROR, delivery(error = "boom-3"), now.plusSeconds(300)))
            val terminal = store.listRuns(created.id).single()
            assertEquals(AutomationRunStatus.ERROR, terminal.status)
            assertNotNull(terminal.times.finishedAt)
            assertNull(terminal.times.nextAttemptAt)
            assertFalse(store.retryOrFinish(third, AutomationRunStatus.ERROR, delivery(), now.plusSeconds(360)))
            assertEquals(1L, count(db, "automation_runs"))
        }
        open().use { db ->
            val reopened = SqlAutomationStore({ db }, { zone }).listRuns("auto_missing")
            assertTrue(reopened.isEmpty())
        }
    }

    @Test
    fun disabledScheduleDoesNotSilentlyRetryButManualExplicitDoes() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val scheduled = store.create(draft(), now)
            setNextRun(db, scheduled.id, now.minusSeconds(1))
            val claim = store.claimScheduled(scheduled.id, now.minusSeconds(1), "owner-a", now)!!
            store.setEnabled(scheduled.id, 1L, false, now.plusSeconds(5))
            assertTrue(store.retryOrFinish(claim, AutomationRunStatus.ERROR, delivery(error = "boom"), now.plusSeconds(10)))
            assertEquals(AutomationRunStatus.RETRYING, store.listRuns(scheduled.id).single().status)
            assertNull(store.claimRetry(claim.run.id, "owner-b", now.plusSeconds(70)))
            assertEquals(AutomationRunStatus.CANCELLED, store.listRuns(scheduled.id).single().status)

            val manual = store.claimManual(scheduled.id, 2L, "owner-m", now.plusSeconds(80))
            assertTrue(store.retryOrFinish(manual, AutomationRunStatus.ERROR, delivery(error = "boom"), now.plusSeconds(90)))
            val retry = store.claimRetry(manual.run.id, "owner-m2", now.plusSeconds(150))
            assertNotNull(retry)
            assertEquals(AutomationRunStatus.RUNNING, retry!!.run.status)
        }
    }

    @Test
    fun dueRetryIdsComparesInstantsNotText() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft(), now)
            insertRetrying(db, "run_text_late", created.id, "2026-12-07T23:00:00+00:00")
            insertRetrying(db, "run_instant_early", created.id, "2026-12-08T05:00:00+08:00")
            assertEquals(listOf("run_instant_early"), store.dueRetryIds(Instant.parse("2026-12-07T22:00:00Z")))
            assertEquals(setOf("run_instant_early", "run_text_late"), store.dueRetryIds(Instant.parse("2026-12-08T00:00:00Z")).toSet())
        }
    }

    @Test
    fun recoveryCandidatesQueryStaleOwnersWithoutWriting() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft(), now)
            insertRunning(db, "run_foreign", created.id, "owner-old", now.plusSeconds(600))
            insertRunning(db, "run_mine", created.id, "owner-new", now.plusSeconds(600))
            insertRunning(db, "run_expired", created.id, "owner-new", now.minusSeconds(1))
            val before = count(db, "automation_runs")

            val candidates = store.recoveryCandidates("owner-new", now)
            assertEquals(setOf("run_foreign", "run_expired"), candidates.map { it.run.id }.toSet())
            assertEquals(before, count(db, "automation_runs"))
            assertEquals(AutomationRunStatus.RUNNING, store.getRun("run_foreign")!!.status)
            assertEquals(3L, count(db, "automation_runs"))
        }
    }

    @Test
    fun terminalHistoryIsPrunedToTwoHundredPerDefinitionAndActiveSurvives() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft(), now)
            repeat(205) { index ->
                insertTerminal(db, "run_old_$index", created.id, now.plusSeconds(index.toLong()))
            }
            setNextRun(db, created.id, now.minusSeconds(1))
            val claim = store.claimScheduled(created.id, now.minusSeconds(1), "owner-a", now.plusSeconds(1000))!!
            assertTrue(store.finish(claim, AutomationRunStatus.SUCCESS, delivery(), now.plusSeconds(1001)))
            val terminalCount = db.query(
                "SELECT COUNT(*) FROM automation_runs WHERE automation_id=? AND status NOT IN ('queued','running','retrying')",
                listOf(SqlValue.Text(created.id)),
            ) { it.long(0) }.single()
            assertEquals(200L, terminalCount)
        }
    }

    @Test
    fun toStringRedactsBusinessTextAndProfile() {
        val agent = AutomationAgent(
            prompt = "秘密提示",
            sessionMode = AutomationSessionMode.NAMED,
            modelId = "model-a",
            trustedProfileJson = """{"secret-profile":"abc"}""",
        )
        val draft = AutomationDraft(
            name = "秘密名称",
            schedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = "09:00"),
            prompt = "秘密正文",
            enabled = true,
            action = AutomationAction.AGENT_TURN,
            agent = agent,
        )
        val delivery = AutomationDelivery("sess", listOf("notification"), "秘密摘要", "秘密错误")
        assertFalse(draft.toString().contains("秘密"))
        assertFalse(agent.toString().contains("秘密"))
        assertFalse(agent.toString().contains("secret-profile"))
        assertFalse(delivery.toString().contains("秘密"))
    }

    @Test
    fun futureOnceManualRunDoesNotConsumeTheScheduledSlot() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val slot = Instant.parse("2026-12-09T09:00:00+08:00")
            val created = store.create(draft(schedule = onceSchedule(date = "2026-12-09")), now)
            assertEquals(slot, created.timing.nextRunAt)
            val manual = store.claimManual(created.id, 1L, "owner-a", now)
            assertEquals(AutomationRunStatus.RUNNING, manual.run.status)
            store.cancel(manual.run.id, now.plusSeconds(5))
            val after = store.get(created.id)!!
            assertTrue(after.draft.enabled)
            assertEquals(slot, after.timing.nextRunAt)
            assertNull(store.claimRetry(manual.run.id, "owner-b", now.plusSeconds(100)))
        }
    }

    @Test
    fun claimRetryRefusesWhenAnotherActiveRunExistsUnlessItIsRetrying() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft(), now)
            insertRetrying(db, "run_old", created.id, "2026-12-08T01:00:00+00:00")
            insertRun(db, "run_blocker", created.id, "running", "owner-x", now)
            assertNull(store.claimRetry("run_old", "owner-b", now))
            assertEquals(1, attemptRaw(db, "run_old"))
            assertEquals("retrying", statusRaw(db, "run_old"))

            db.execute(
                "UPDATE automation_runs SET status='success',finished_at=? WHERE id=?",
                listOf(SqlValue.Text("2026-12-08T01:00:00+00:00"), SqlValue.Text("run_blocker")),
            )
            insertRetrying(db, "run_sibling", created.id, "2026-12-08T01:00:00+00:00")
            val claimed = store.claimRetry("run_old", "owner-b", now)
            assertNotNull(claimed)
            assertEquals(2, claimed!!.run.attempt.attempt)
        }
    }

    @Test
    fun scheduleRetryKeepsPreviouslyDeliveredMarkers() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(draft(), now)
            setNextRun(db, created.id, now.minusSeconds(1))
            val claim = store.claimScheduled(created.id, now.minusSeconds(1), "owner-a", now)!!
            db.execute(
                "UPDATE automation_runs SET delivered_json=? WHERE id=?",
                listOf(SqlValue.Text("""["todo"]"""), SqlValue.Text(claim.run.id)),
            )
            val refreshed = store.getRun(claim.run.id)!!
            assertTrue(
                store.retryOrFinish(
                    claim.copy(run = refreshed),
                    AutomationRunStatus.ERROR,
                    AutomationDelivery("sess", listOf("notification"), null, "boom"),
                    now,
                ),
            )
            val stored = store.getRun(claim.run.id)!!
            assertEquals(AutomationRunStatus.RETRYING, stored.status)
            assertEquals(listOf("todo", "notification"), stored.delivery.markers)
        }
    }

    private fun draft(
        schedule: AutomationSchedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = "09:00"),
        catchUp: AutomationCatchUp = AutomationCatchUp.RUN_ONCE,
        options: AutomationOptions = AutomationOptions(catchUp = catchUp),
    ): AutomationDraft = AutomationDraft(
        name = "计划",
        schedule = schedule,
        prompt = "提示",
        enabled = true,
        action = AutomationAction.NOTIFY,
        options = options,
    )

    private fun onceSchedule(date: String = "2026-12-08"): AutomationSchedule =
        AutomationSchedule(AutomationScheduleKind.ONCE, time = "09:00", date = date, timezone = "Asia/Shanghai")

    private fun delivery(summary: String? = null, error: String? = null): AutomationDelivery =
        AutomationDelivery("sess_done", listOf("notification_pending"), summary, error)

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("mistakes.db"), SharedDatabase.MISTAKES, migrations)

    private fun setNextRun(db: SqlDatabase, id: String, slot: Instant) {
        db.execute(
            "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
            listOf(SqlValue.Text(AutomationTimestamps.format(slot)), SqlValue.Text(id)),
        )
    }

    private fun insertImportedOnce(db: SqlDatabase, id: String, scheduleJson: String) {
        db.execute(
            """INSERT INTO automation_definitions(
            id,name,schedule_json,prompt,enabled,created_at,updated_at,source_session_id,last_run_at,next_run_at,
            action_type,heartbeat,agent_prompt,session_mode,model_id,agent_session_id,catch_up_policy,
            max_retries,retry_backoff_seconds,timeout_seconds,trusted_profile_json,version)
            VALUES(?,?,?,?,1,?,?,?,NULL,NULL,'notify',0,NULL,NULL,NULL,NULL,'run_once',2,60,600,NULL,1)""",
            listOf(
                SqlValue.Text(id),
                SqlValue.Text("导入"),
                SqlValue.Text(scheduleJson),
                SqlValue.Text("提示"),
                SqlValue.Text("2026-12-01T00:00:00+00:00"),
                SqlValue.Text("2026-12-01T00:00:00+00:00"),
                SqlValue.Text("sess_source"),
            ),
        )
    }

    private fun insertRun(db: SqlDatabase, runId: String, automationId: String, status: String, owner: String, slot: Instant) {
        db.execute(
            """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
            attempt,max_attempts,claimed_by,claimed_at,started_at,retry_requested,created_at,updated_at)
            VALUES(?,?,?,?,?,?,1,3,?,?,?,0,?,?)""",
            listOf(
                SqlValue.Text(runId),
                SqlValue.Text(automationId),
                SqlValue.Text("schedule:$automationId:$runId"),
                SqlValue.Text("schedule"),
                SqlValue.Text(AutomationTimestamps.format(slot)),
                SqlValue.Text(status),
                SqlValue.Text(owner),
                SqlValue.Text(AutomationTimestamps.format(slot)),
                SqlValue.Text(AutomationTimestamps.format(slot)),
                SqlValue.Text(AutomationTimestamps.format(slot)),
                SqlValue.Text(AutomationTimestamps.format(slot)),
            ),
        )
    }

    private fun insertRunning(db: SqlDatabase, runId: String, automationId: String, owner: String, lease: Instant) {
        db.execute(
            """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
            attempt,max_attempts,claimed_by,claimed_at,lease_expires_at,started_at,retry_requested,created_at,updated_at)
            VALUES(?,?,?,?,?,'running',1,3,?,?,?,?,0,?,?)""",
            listOf(
                SqlValue.Text(runId),
                SqlValue.Text(automationId),
                SqlValue.Text("manual:$runId"),
                SqlValue.Text("manual"),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(owner),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(lease)),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(now)),
            ),
        )
    }

    private fun insertRetrying(db: SqlDatabase, runId: String, automationId: String, nextAttemptAt: String) {
        db.execute(
            """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
            attempt,max_attempts,next_attempt_at,retry_requested,created_at,updated_at)
            VALUES(?,?,?,?,?,'retrying',1,3,?,0,?,?)""",
            listOf(
                SqlValue.Text(runId),
                SqlValue.Text(automationId),
                SqlValue.Text("manual:$runId"),
                SqlValue.Text("manual"),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(nextAttemptAt),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(now)),
            ),
        )
    }

    private fun insertTerminal(db: SqlDatabase, runId: String, automationId: String, createdAt: Instant) {
        db.execute(
            """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
            attempt,max_attempts,finished_at,retry_requested,created_at,updated_at)
            VALUES(?,?,?,?,?,'success',1,3,?,0,?,?)""",
            listOf(
                SqlValue.Text(runId),
                SqlValue.Text(automationId),
                SqlValue.Text("manual:$runId"),
                SqlValue.Text("manual"),
                SqlValue.Text(AutomationTimestamps.format(createdAt)),
                SqlValue.Text(AutomationTimestamps.format(createdAt)),
                SqlValue.Text(AutomationTimestamps.format(createdAt)),
                SqlValue.Text(AutomationTimestamps.format(createdAt)),
            ),
        )
    }

    private fun enabledRaw(db: SqlDatabase, id: String): Long =
        db.query("SELECT enabled FROM automation_definitions WHERE id=?", listOf(SqlValue.Text(id))) { it.long(0) }.single()

    private fun retryRequestedRaw(db: SqlDatabase, runId: String): Long =
        db.query("SELECT retry_requested FROM automation_runs WHERE id=?", listOf(SqlValue.Text(runId))) { it.long(0) }.single()

    private fun attemptRaw(db: SqlDatabase, runId: String): Int =
        db.query("SELECT attempt FROM automation_runs WHERE id=?", listOf(SqlValue.Text(runId))) { it.long(0) }.single().toInt()

    private fun statusRaw(db: SqlDatabase, runId: String): String =
        db.query("SELECT status FROM automation_runs WHERE id=?", listOf(SqlValue.Text(runId))) { it.text(0) }.single()

    private fun count(db: SqlDatabase, table: String): Long = db.query("SELECT COUNT(*) FROM $table", emptyList()) { it.long(0) }.single()
}
