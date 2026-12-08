package com.deepstudent.app.scheduling.automation

import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class S325AutomationSchedulerTest {
    private val root = Files.createTempDirectory("s325-scheduler-a").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val zone = ZoneId.of("Asia/Shanghai")
    private val clock = MutableClock(Instant.parse("2026-12-08T00:00:00Z"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun cleanup() {
        scope.cancel()
        root.deleteRecursively()
    }

    @Test
    fun earlyWakeRunsNothingAndDuplicateWakeClaimsOnce() = runBlocking {
        open().use { db ->
            val fixture = Fixture(db)
            val created = fixture.schedules.create(intervalDraft(minutes = 5))

            val firstWake = fixture.wakeups.forDefinition(created.id).last()
            val slot = created.timing.nextRunAt!!
            assertEquals(slot, firstWake.at)

            clock.now = slot.minusSeconds(1)
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runWorker(wakeRequest(firstWake)))
            assertEquals(0, fixture.counts.get())
            assertEquals(0L, runCount(db))

            clock.now = slot.plusSeconds(1)
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runWorker(wakeRequest(firstWake)))
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runWorker(wakeRequest(firstWake)))
            assertEquals(1, fixture.counts.get())
            assertEquals(1L, runCount(db))
            assertEquals(1L, fixture.schedules.list().single().version)

            val disabled = fixture.schedules.setEnabled(created.id, 1L, false)
            assertEquals(false, disabled.definition.draft.enabled)
            clock.now = slot.plusSeconds(60 * 5)
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runWorker(wakeRequest(firstWake)))
            assertEquals(1, fixture.counts.get())
            assertEquals(listOf(fixture.schedules.scheduleId(created.id)), fixture.wakeups.cancelledAll)
        }
    }

    @Test
    fun ordinaryCompletionRegistersNextWakeWithoutCancellingItself() = runBlocking {
        open().use { db ->
            val fixture = Fixture(db)
            val created = fixture.schedules.create(intervalDraft(minutes = 5))
            val slot = created.timing.nextRunAt!!
            clock.now = slot.plusSeconds(1)

            assertEquals(
                ScheduledWorkOutcome.Done,
                fixture.schedules.runWorker(wakeRequest(fixture.wakeups.forDefinition(created.id).last())),
            )
            assertEquals(1, fixture.counts.get())
            val persistedNext = fixture.schedules.list().single().timing.nextRunAt!!
            assertTrue(persistedNext.isAfter(slot))
            val nextWake = fixture.wakeups.forDefinition(created.id).last()
            assertEquals(persistedNext, nextWake.at)
            assertEquals(persistedNext.toEpochMilli(), nextWake.occurrence.value)
            assertTrue(fixture.wakeups.cancelledAll.isEmpty())

            clock.now = persistedNext.minusSeconds(1)
            val reopened = fixture.reopen().schedules
            assertEquals(ScheduledWorkOutcome.Done, reopened.runWorker(wakeRequest(nextWake)))
            assertEquals(1, fixture.counts.get())

            clock.now = persistedNext.plusSeconds(1)
            assertEquals(ScheduledWorkOutcome.Done, reopened.runWorker(wakeRequest(nextWake)))
            assertEquals(2, fixture.counts.get())
            assertEquals(2L, runCount(db))
        }
    }

    @Test
    fun ledgerRetryIsDueBeforeNextScheduledSlot() = runBlocking {
        open().use { db ->
            val fixture = Fixture(db, RetryActions())
            val created = fixture.schedules.create(intervalDraft(minutes = 30))
            val slot = created.timing.nextRunAt!!
            clock.now = slot
            assertEquals(
                ScheduledWorkOutcome.Retry,
                fixture.schedules.runWorker(wakeRequest(fixture.wakeups.forDefinition(created.id).last())),
            )
            assertEquals(1, fixture.counts.get())

            val wake = fixture.wakeups.forDefinition(created.id).last()
            assertEquals(clock.now.plusSeconds(60), wake.at)
            assertEquals("retrying", runStatus(db))

            clock.now = clock.now.plusSeconds(59)
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runWorker(wakeRequest(wake)))
            assertEquals(1, fixture.counts.get())

            clock.now = clock.now.plusSeconds(1)
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runWorker(wakeRequest(wake)))
            assertEquals(2, fixture.counts.get())
            val run = db.query("SELECT attempt,status FROM automation_runs", emptyList()) {
                it.long(0) to it.text(1)
            }.single()
            assertEquals(2L, run.first)
            assertEquals("success", run.second)
        }
    }

    @Test
    fun cancelAndDisableReallyStopTheInFlightJobAndNeverReplayTheSlot() = runBlocking {
        open().use { db ->
            val started = CompletableDeferred<Unit>()
            val finished = AtomicInteger()
            val actions = AutomationActionPort { _ ->
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    finished.incrementAndGet()
                }
            }
            val fixture = Fixture(db, actions, counts = AtomicInteger())
            val created = fixture.schedules.create(intervalDraft(minutes = 5))
            clock.now = created.timing.nextRunAt!!
            val wake = fixture.wakeups.forDefinition(created.id).last()
            val worker = scope.launch { fixture.schedules.runWorker(wakeRequest(wake)) }
            withTimeout(5_000) { started.await() }
            val runId = db.query("SELECT id FROM automation_runs WHERE status='running'", emptyList()) { it.text(0) }.single()
            assertTrue(fixture.schedules.cancel(runId))
            withTimeout(5_000) { worker.join() }
            assertEquals(1, finished.get())
            assertEquals("cancelled", statusOf(db, runId))
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runWorker(wakeRequest(wake)))
            assertEquals(1L, runCount(db))
            assertEquals(1, finished.get())

            val second = CompletableDeferred<Unit>()
            val secondPort = AutomationActionPort { _ ->
                second.complete(Unit)
                awaitCancellation()
            }
            val nextFixture = fixture.reopen(secondPort, counts = AtomicInteger())
            val createdAgain = nextFixture.schedules.create(intervalDraft(minutes = 5, name = "disable-me"))
            clock.now = createdAgain.timing.nextRunAt!!
            val wakeAgain = nextFixture.wakeups.forDefinition(createdAgain.id).last()
            val secondWorker = scope.launch { nextFixture.schedules.runWorker(wakeRequest(wakeAgain)) }
            withTimeout(5_000) { second.await() }
            val disabled = nextFixture.schedules.setEnabled(createdAgain.id, 1L, false)
            assertEquals(1, disabled.runningRunIds.size)
            withTimeout(5_000) { secondWorker.join() }
            assertEquals("cancelled", statusOf(db, disabled.runningRunIds.single()))
            assertTrue(nextFixture.wakeups.cancelledAll.contains(nextFixture.schedules.scheduleId(createdAgain.id)))
        }
    }

    @Test
    fun skipWritesLedgerAndRunNowKeepsPlan() = runBlocking {
        open().use { db ->
            val fixture = Fixture(db)
            val skip = fixture.schedules.create(intervalDraft(minutes = 5, catchUp = AutomationCatchUp.SKIP, name = "skip"))
            setNextRun(db, skip.id, clock.now.minusSeconds(30 * 60))
            fixture.schedules.replan(skip.id)
            clock.now = clock.now.plusSeconds(1)
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runWorker(wakeRequest(fixture.wakeups.forDefinition(skip.id).last())))
            assertEquals(0, fixture.counts.get())
            assertEquals(1L, skippedCount(db))

            val manual = fixture.schedules.create(intervalDraft(minutes = 5, name = "manual"))
            clock.now = manual.timing.nextRunAt!!
            val stale = try {
                fixture.schedules.runNow(manual.id, 99L)
                null
            } catch (failure: RuntimeException) {
                failure
            }
            assertTrue(stale != null)
            assertEquals(0, fixture.counts.get())
            assertEquals(ScheduledWorkOutcome.Done, fixture.schedules.runNow(manual.id, 1L))
            assertEquals(1, fixture.counts.get())
            assertEquals(manual.timing.nextRunAt, fixture.schedules.list().single { it.id == manual.id }.timing.nextRunAt)
        }
    }

    @Test
    fun stoppingWorkerCancelsOnlyItsOwnActionBeforeReturning() = runBlocking {
        open().use { db ->
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val actions = AutomationActionPort {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
            val fixture = Fixture(db, actions)
            val definition = fixture.schedules.create(intervalDraft(minutes = 5))
            clock.now = checkNotNull(definition.timing.nextRunAt)
            val wake = fixture.wakeups.forDefinition(definition.id).last()
            val worker = scope.launch { fixture.schedules.runWorker(wakeRequest(wake)) }
            try {
                withTimeout(5_000) { started.await() }
                worker.cancel()
                withTimeout(5_000) { worker.join() }
                assertTrue("Worker cancellation left the action alive", stopped.isCompleted)
                assertEquals("error", runStatus(db))
            } finally {
                scope.coroutineContext[Job]!!.children.toList().forEach { it.cancel() }
                withTimeout(5_000) { stopped.await() }
            }
        }
    }

    private inner class Fixture(
        private val db: SqlDatabase,
        actionPort: AutomationActionPort = CountingActions(),
        val counts: AtomicInteger = when (actionPort) {
            is CountingActions -> actionPort.count
            is RetryActions -> actionPort.count
            else -> AtomicInteger()
        },
    ) {
        val actions = actionPort
        private lateinit var lateinitSchedules: MainAutomationSchedules
        val wakeups: RecordingWakeup = RecordingWakeup { id: ScheduleId -> lateinitSchedules.definitionFor(id) }
        init {
            lateinitSchedules = MainAutomationSchedules(
                SqlAutomationStore({ db }, { zone }),
                wakeups,
                actions,
                WallClock { clock.now },
                { zone },
                "owner-a325",
                scope,
            )
        }
        val schedules: MainAutomationSchedules get() = lateinitSchedules

        fun reopen(
            replacement: AutomationActionPort = actions,
            counts: AtomicInteger? = if (replacement === actions) this.counts else null,
        ): Fixture = if (counts != null) Fixture(db, replacement, counts) else Fixture(db, replacement)
    }

    private fun intervalDraft(
        minutes: Int,
        catchUp: AutomationCatchUp = AutomationCatchUp.RUN_ONCE,
        name: String = "合成",
    ): AutomationDraft = AutomationDraft(
        name = name,
        schedule = AutomationSchedule(AutomationScheduleKind.INTERVAL, intervalMinutes = minutes),
        prompt = "合成提示",
        enabled = true,
        action = AutomationAction.NOTIFY,
        options = AutomationOptions(catchUp = catchUp),
    )

    private fun wakeRequest(record: Wakeup) = ScheduledWorkRequest(record.scheduleId, record.occurrence)

    private fun setNextRun(db: SqlDatabase, id: String, at: Instant) {
        db.execute(
            "UPDATE automation_definitions SET next_run_at=? WHERE id=?",
            listOf(
                SqlValue.Text(java.time.format.DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(at)),
                SqlValue.Text(id),
            ),
        )
    }

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("mistakes.db"), SharedDatabase.MISTAKES, migrations)

    private fun runCount(db: SqlDatabase): Long = count(db, "automation_runs")

    private fun runStatus(db: SqlDatabase): String = db.query("SELECT status FROM automation_runs", emptyList()) { it.text(0) }.single()

    private fun statusOf(db: SqlDatabase, runId: String): String =
        db.query("SELECT status FROM automation_runs WHERE id=?", listOf(SqlValue.Text(runId))) { it.text(0) }.single()

    private fun skippedCount(db: SqlDatabase): Long =
        db.query("SELECT COUNT(*) FROM automation_runs WHERE status='skipped'", emptyList()) { it.long(0) }.single()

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

        fun forDefinition(id: String): List<Wakeup> = entries.filter { it.definitionId == id }
    }

    private class CountingActions : AutomationActionPort {
        val count = AtomicInteger()
        override suspend fun perform(claim: AutomationClaim): AutomationActionOutcome {
            count.incrementAndGet()
            return AutomationActionOutcome(AutomationRunStatus.SUCCESS, AutomationDelivery(null, emptyList(), "ok", null))
        }
    }

    /** First attempt errors so the ledger queues a retry; the second attempt succeeds. */
    private class RetryActions : AutomationActionPort {
        val count = AtomicInteger()
        override suspend fun perform(claim: AutomationClaim): AutomationActionOutcome {
            val attempt = count.incrementAndGet()
            return if (attempt == 1) {
                AutomationActionOutcome(
                    AutomationRunStatus.ERROR,
                    AutomationDelivery(null, emptyList(), null, "boom"),
                    retryable = true,
                )
            } else {
                AutomationActionOutcome(AutomationRunStatus.SUCCESS, AutomationDelivery(null, emptyList(), "ok", null))
            }
        }
    }
}
