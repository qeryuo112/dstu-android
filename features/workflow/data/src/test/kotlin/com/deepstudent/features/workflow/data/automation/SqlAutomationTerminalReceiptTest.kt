package com.deepstudent.features.workflow.data.automation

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

/**
 * Terminal receipt and agent settlement fences on a real SQLite file: what a stale admission may
 * leave behind, when a retryable failure owes the receipt, and which finished runs are visible to
 * the redelivery query.
 */
class SqlAutomationTerminalReceiptTest {
    private val root = Files.createTempDirectory("s325-terminal-receipt").toFile()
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
    fun editedDefinitionClosesTheOldRunAsAdmissionErrorWithoutTouchingTheNewOne() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(agentDraft(), now)
            val slot = Instant.parse("2026-12-08T09:00:00+08:00")
            setNextRun(db, created.id, slot)
            val claim = store.claimScheduled(created.id, slot, "owner-a", slot.plusSeconds(5))!!
            // A user edit after admission bumps the version and changes the durable definition.
            val edited = store.update(
                created.id,
                1L,
                agentDraft().copy(name = "改名后", agent = AutomationAgent(prompt = "新提示", sessionMode = AutomationSessionMode.NAMED)),
                slot.plusSeconds(10),
            )
            assertEquals(2L, edited.version)

            val settled = store.finishAgent(
                AgentSettlement(
                    claim = claim,
                    status = AutomationRunStatus.SUCCESS,
                    delivery = AutomationDelivery("sess_live", emptyList(), "旧答复", null),
                    now = slot.plusSeconds(20),
                    expectedVersion = 1L,
                    pendingMarker = PENDING,
                    staleCode = STALE,
                ),
                AgentFence(namedSessionId = "sess_live"),
            )

            assertTrue(settled)
            val stale = store.listRuns(created.id).single()
            assertEquals(AutomationRunStatus.ERROR, stale.status)
            assertEquals(STALE, stale.delivery.error)
            assertNull(stale.delivery.summary)
            assertNull(stale.delivery.sessionId)
            assertFalse(PENDING in stale.delivery.markers)
            assertTrue(stale.delivery.markers.isEmpty())
            assertTrue(store.pendingNotificationRuns(slot.plusSeconds(30)).isEmpty())

            val after = store.get(created.id)!!
            assertEquals(2L, after.version)
            assertEquals("改名后", after.draft.name)
            assertNull(after.agentSessionId)
        }
    }

    @Test
    fun zeroRetriesWritesTheTerminalReceiptOnceAndStillRetryableKeepsOnlyRetrying() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(agentDraft(options = AutomationOptions(catchUp = AutomationCatchUp.RUN_ONCE, maxRetries = 0)), now)
            val slot = Instant.parse("2026-12-08T09:00:00+08:00")
            setNextRun(db, created.id, slot)
            val claim = store.claimScheduled(created.id, slot, "owner-a", slot.plusSeconds(5))!!

            assertTrue(
                store.finishAgent(
                    settlement(claim, AutomationRunStatus.TIMEOUT, slot.plusSeconds(10)),
                    AgentFence(namedSessionId = null),
                    allowRetry = true,
                ),
            )
            val terminal = store.listRuns(created.id).single()
            assertEquals(AutomationRunStatus.TIMEOUT, terminal.status)
            assertNotNull(terminal.times.finishedAt)
            assertEquals(listOf(PENDING), terminal.delivery.markers)
            assertEquals(listOf(terminal.id), store.pendingNotificationRuns(slot.plusSeconds(20)).map { it.id })

            val retryable = store.create(agentDraft(options = AutomationOptions(catchUp = AutomationCatchUp.RUN_ONCE, maxRetries = 2)), now)
            setNextRun(db, retryable.id, slot)
            val first = store.claimScheduled(retryable.id, slot, "owner-b", slot.plusSeconds(25))!!
            assertTrue(
                store.finishAgent(
                    settlement(first, AutomationRunStatus.ERROR, slot.plusSeconds(30)),
                    AgentFence(namedSessionId = null),
                    allowRetry = true,
                ),
            )
            val retrying = store.listRuns(retryable.id).single()
            assertEquals(AutomationRunStatus.RETRYING, retrying.status)
            assertNull(retrying.times.finishedAt)
            assertTrue(PENDING !in retrying.delivery.markers)
            assertTrue(store.pendingNotificationRuns(slot.plusSeconds(40)).none { it.automationId == retryable.id })

            // Reclaiming the same run keeps one attempt decision and one receipt at exhaustion.
            val second = store.claimRetry(first.run.id, "owner-c", slot.plusSeconds(90))!!
            assertEquals(2, second.run.attempt.attempt)
            assertTrue(
                store.finishAgent(
                    settlement(second, AutomationRunStatus.ERROR, slot.plusSeconds(100)),
                    AgentFence(namedSessionId = null),
                    allowRetry = true,
                ),
            )
            val stillRetrying = store.listRuns(retryable.id).single()
            assertEquals(AutomationRunStatus.RETRYING, stillRetrying.status)
            assertTrue(PENDING !in stillRetrying.delivery.markers)

            val third = store.claimRetry(first.run.id, "owner-d", slot.plusSeconds(240))!!
            assertEquals(3, third.run.attempt.attempt)
            assertTrue(
                store.finishAgent(
                    settlement(third, AutomationRunStatus.ERROR, slot.plusSeconds(250)),
                    AgentFence(namedSessionId = null),
                    allowRetry = true,
                ),
            )
            val exhausted = store.listRuns(retryable.id).single()
            assertEquals(AutomationRunStatus.ERROR, exhausted.status)
            assertEquals(listOf(PENDING), exhausted.delivery.markers)
            assertEquals(2L, count(db, "automation_runs"))
        }
    }

    @Test
    fun pendingQueryIgnoresMarkerlessHistoryAndRespectsLimitAndAutomationFilter() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val noisy = store.create(agentDraft(name = "嘈杂"), now)
            val target = store.create(agentDraft(name = "目标"), now)
            // Nine older terminal runs that carry no receipt must never consume the limit.
            repeat(9) { index ->
                insertTerminal(db, "run_plain_$index", noisy.id, "success", "[]", now.minusSeconds(600L - index))
            }
            insertTerminal(db, "run_done", noisy.id, "success", """["notification"]""", now.minusSeconds(900))
            insertTerminal(
                db,
                "run_other_future",
                target.id,
                "success",
                PENDING_JSON,
                now.minusSeconds(300),
                nextAttempt = "2026-12-08T03:00:00+00:00",
            )
            insertTerminal(db, "run_mine", target.id, "error", PENDING_JSON, now.minusSeconds(200))

            val oldestFirst = store.pendingNotificationRuns(now.plusSeconds(3600), 8)
            assertEquals(listOf("run_other_future", "run_mine"), oldestFirst.map { it.id })

            // A due time in the future hides the receipt until its instant, regardless of text offset.
            assertTrue(store.pendingNotificationRuns(now, 8).none { it.id == "run_other_future" })
            assertEquals(
                listOf("run_other_future", "run_mine"),
                store.pendingNotificationRuns(Instant.parse("2026-12-08T11:00:00+08:00"), 8).map { it.id },
            )

            assertEquals(listOf("run_mine"), store.pendingNotificationRuns(now, 1, target.id).map { it.id })
            assertEquals(listOf("run_mine"), store.pendingNotificationRuns(now, 8, target.id).map { it.id })
            assertTrue(store.pendingNotificationRuns(now, 8, "auto_missing").isEmpty())

            // Retrying is not a terminal receipt even when its stored markers still mention one.
            insertRetrying(db, "run_retrying", target.id, "2026-12-08T02:00:00Z", PENDING_JSON)
            assertTrue(store.pendingNotificationRuns(now.plusSeconds(3600), 8).none { it.id == "run_retrying" })
        }
    }

    @Test
    fun nextPendingNotificationAtIsStableAcrossQueriesAndPrefersRetryTime() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(agentDraft(), now)
            assertNull(store.nextPendingNotificationAt(created.id))

            insertTerminal(
                db,
                "run_old",
                created.id,
                "success",
                PENDING_JSON,
                now.minusSeconds(900),
                nextAttempt = "2026-12-08T10:00:00+08:00",
            )
            insertTerminal(db, "run_plain", created.id, "success", "[]", now.minusSeconds(60))

            assertEquals(Instant.parse("2026-12-08T02:00:00Z"), store.nextPendingNotificationAt(created.id))
            assertEquals(Instant.parse("2026-12-08T02:00:00Z"), store.nextPendingNotificationAt(created.id))
            assertNull(store.nextPendingNotificationAt("auto_missing"))
        }
    }

    @Test
    fun deliveredReceiptClearsPendingAndRetryTimeEvenWhenTheBackupAlreadyCarriedTheChannel() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(agentDraft(), now)
            insertTerminal(
                db,
                "run_backup",
                created.id,
                "success",
                """["notification","todo","$PENDING"]""",
                now.minusSeconds(600),
                nextAttempt = "2026-12-08T03:00:00+00:00",
            )
            val run = store.listRuns(created.id).single()
            assertTrue(PENDING in run.delivery.markers)

            assertTrue(store.markDelivery(run, "notification", present = true, alsoClear = PENDING))

            val cleared = store.listRuns(created.id).single()
            assertEquals(listOf("notification", "todo"), cleared.delivery.markers)
            assertNull(cleared.times.nextAttemptAt)
            assertTrue(store.pendingNotificationRuns(now.plusSeconds(3600)).isEmpty())
            // The other markers survive, so the shared todo receipt is not rewritten.
            assertTrue("todo" in cleared.delivery.markers)
        }
    }

    @Test
    fun retryTimeAndMarkerWritesRefuseAStaleAttemptOrStatus() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(agentDraft(), now)
            insertTerminal(db, "run_pending", created.id, "error", PENDING_JSON, now.minusSeconds(120))
            val run = store.listRuns(created.id).single()
            assertNotNull(run)

            assertTrue(store.setPendingRetryAt(run, now.plusSeconds(300), now))
            assertEquals(now.plusSeconds(300), store.listRuns(created.id).single().times.nextAttemptAt)

            val staleAttempt = run.copy(attempt = run.attempt.copy(attempt = run.attempt.attempt + 1))
            assertFalse(store.setPendingRetryAt(staleAttempt, now.plusSeconds(600), now))
            val staleStatus = run.copy(status = AutomationRunStatus.SUCCESS)
            assertFalse(store.setPendingRetryAt(staleStatus, now.plusSeconds(600), now))
            assertEquals(now.plusSeconds(300), store.listRuns(created.id).single().times.nextAttemptAt)

            assertFalse(store.markDelivery(staleAttempt, "notification", present = true))
            assertFalse(store.markDelivery(staleStatus, "notification", present = true))
            assertEquals(listOf(PENDING), store.listRuns(created.id).single().delivery.markers)

            // A receipt already cleared by another owner cannot take a new retry time.
            assertTrue(store.markDelivery(run, "notification", present = true, alsoClear = PENDING))
            assertFalse(store.setPendingRetryAt(run, now.plusSeconds(900), now))
        }
    }

    @Test
    fun invalidMarkerJsonNeverHidesOrBreaksThePendingQuery() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(agentDraft(), now)
            insertTerminal(db, "run_bad", created.id, "timeout", "not-json", now.minusSeconds(500))
            insertTerminal(db, "run_object", created.id, "spawn_error", """{"notification_pending":true}""", now.minusSeconds(400))
            insertTerminal(db, "run_good", created.id, "success", PENDING_JSON, now.minusSeconds(300))

            assertEquals(listOf("run_good"), store.pendingNotificationRuns(now).map { it.id })
            assertEquals(Instant.parse("2026-12-08T02:00:00Z").minusSeconds(300), store.nextPendingNotificationAt(created.id))
        }
    }

    @Test
    fun kotlinSideMarkerFilterWouldLoseTheReceiptBehindOlderHistory() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(agentDraft(), now)
            repeat(9) { index ->
                insertTerminal(db, "run_plain_$index", created.id, "success", "[]", now.minusSeconds(600L - index))
            }
            insertTerminal(db, "run_pending", created.id, "success", PENDING_JSON, now.minusSeconds(100))

            // The previous shape filtered markers in Kotlin after LIMIT, so older markerless rows
            // exhausted the page and the receipt was never delivered.
            val oldShape = db.readSnapshot {
                query(
                    "SELECT id,delivered_json FROM automation_runs WHERE status IN ('success','error','timeout','spawn_error') " +
                        "AND (next_attempt_at IS NULL OR next_attempt_at<=?) ORDER BY updated_at ASC,id ASC LIMIT ?",
                    listOf(SqlValue.Text(AutomationTimestamps.format(now)), SqlValue.Integer(8L)),
                ) { it.text(0) to it.text(1) }
                    .filter { (_, delivered) -> "notification_pending" in delivered }
            }
            assertTrue(oldShape.isEmpty())

            val actual = store.pendingNotificationRuns(now, 8)
            assertEquals(listOf("run_pending"), actual.map { it.id })
        }
    }

    private fun settlement(claim: com.deepstudent.features.workflow.api.AutomationClaim, status: AutomationRunStatus, at: Instant) =
        AgentSettlement(
            claim = claim,
            status = status,
            delivery = AutomationDelivery(null, emptyList(), null, "boom"),
            now = at,
            expectedVersion = claim.definition.version,
            pendingMarker = PENDING,
            staleCode = STALE,
        )

    private fun agentDraft(
        name: String = "代理计划",
        options: AutomationOptions = AutomationOptions(catchUp = AutomationCatchUp.RUN_ONCE, maxRetries = 2),
    ): AutomationDraft = AutomationDraft(
        name = name,
        schedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = "09:00"),
        prompt = "提示",
        enabled = true,
        action = AutomationAction.AGENT_TURN,
        agent = AutomationAgent(prompt = "总结", sessionMode = AutomationSessionMode.NAMED),
        options = options,
    )

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("mistakes.db"), SharedDatabase.MISTAKES, migrations)

    private fun setNextRun(db: SqlDatabase, id: String, slot: Instant) {
        db.execute(
            "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
            listOf(SqlValue.Text(AutomationTimestamps.format(slot)), SqlValue.Text(id)),
        )
    }

    private fun insertTerminal(
        db: SqlDatabase,
        runId: String,
        automationId: String,
        status: String,
        deliveredJson: String,
        at: Instant,
        nextAttempt: String? = null,
    ) {
        db.execute(
            """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
            attempt,max_attempts,finished_at,next_attempt_at,delivered_json,summary,error,retry_requested,created_at,updated_at)
            VALUES(?,?,?,?,?,?,1,3,?,?,?,?,?,0,?,?)""",
            listOf(
                SqlValue.Text(runId),
                SqlValue.Text(automationId),
                SqlValue.Text("manual:$runId"),
                SqlValue.Text("manual"),
                SqlValue.Text(AutomationTimestamps.format(at)),
                SqlValue.Text(status),
                SqlValue.Text(AutomationTimestamps.format(at)),
                nextAttempt?.let { SqlValue.Text(it) } ?: SqlValue.Null,
                SqlValue.Text(deliveredJson),
                SqlValue.Text("摘要"),
                SqlValue.Null,
                SqlValue.Text(AutomationTimestamps.format(at)),
                SqlValue.Text(AutomationTimestamps.format(at)),
            ),
        )
    }

    private fun insertRetrying(db: SqlDatabase, runId: String, automationId: String, nextAttemptAt: String, deliveredJson: String) {
        db.execute(
            """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
            attempt,max_attempts,next_attempt_at,delivered_json,retry_requested,created_at,updated_at)
            VALUES(?,?,?,?,?,'retrying',1,3,?,?,0,?,?)""",
            listOf(
                SqlValue.Text(runId),
                SqlValue.Text(automationId),
                SqlValue.Text("manual:$runId"),
                SqlValue.Text("manual"),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(nextAttemptAt),
                SqlValue.Text(deliveredJson),
                SqlValue.Text(AutomationTimestamps.format(now)),
                SqlValue.Text(AutomationTimestamps.format(now)),
            ),
        )
    }

    private fun count(db: SqlDatabase, table: String): Long = db.query("SELECT COUNT(*) FROM $table", emptyList()) { it.long(0) }.single()

    private companion object {
        const val PENDING = "notification_pending"
        const val PENDING_JSON = """["notification_pending"]"""
        const val STALE = "AUTOMATION_ADMISSION_STALE"
    }
}
