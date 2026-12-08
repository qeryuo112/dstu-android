package com.deepstudent.app.workspace

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.MainActivity
import com.deepstudent.app.scheduling.workflow.MainWorkflowSchedules
import com.deepstudent.app.workflowPlanning
import com.deepstudent.app.workflowReplanVisible
import com.deepstudent.app.workflowSchedules
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowPlanDraft
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.RuntimeWorkScheduler
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import com.deepstudent.platform.background.scheduling.ScheduledWorkSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Real isolated-App instrumentation for the scheduled graph route: production planning facade,
 * real WorkManager worker and real workflow.run runtime. Only synthetic ADD 2+3 is used.
 */
class S325GraphScheduledDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun onceScheduleFiresRealWorkerApprovalThenSuccessAndDisables() = runBlocking {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        val app = context.applicationContext as DstuApplication
        val resources = app.runtime()
        val marker = UUID.randomUUID().toString().take(8)
        val zone = ZoneId.systemDefault()
        val now = Instant.now().atZone(zone).withSecond(0).withNano(0)
        val due = now.plusMinutes(1).toInstant()
        val definition = resources.workflows.definitions.create(
            WorkflowDraft(
                "S325 scheduled $marker",
                "",
                WorkflowGraph(
                    nodes = listOf(
                        WorkflowNode("schedule", "schedule", WorkflowAction.Trigger(WorkflowTrigger.SCHEDULE)),
                        WorkflowNode(
                            "add",
                            "add",
                            WorkflowAction.Tool(
                                "builtin-script_add",
                                mapOf(
                                    "a" to WorkflowValue.Literal(JsonValue.integer(2)),
                                    "b" to WorkflowValue.Literal(JsonValue.integer(3)),
                                ),
                            ),
                        ),
                    ),
                    edges = listOf(WorkflowEdge("schedule", "add")),
                ),
                true,
            ),
            Instant.now(),
        )
        // The only trigger is the production planning facade create: it must enqueue real work.
        val plan = app.workflowPlanning().create(
            WorkflowPlanDraft(
                definition.id,
                "schedule",
                AutomationSchedule(
                    kind = AutomationScheduleKind.ONCE,
                    time = "%02d:%02d".format(due.atZone(zone).hour, due.atZone(zone).minute),
                    date = due.atZone(zone).toLocalDate().toString(),
                ),
                AutomationCatchUp.RUN_ONCE,
                true,
            ),
            now.toInstant(),
        )
        assertNotNull(plan.nextAt)
        val waiting = withTimeout(120_000) {
            var found = resources.workflows.history(definition.id).firstOrNull { it.phase == WorkflowRunPhase.WAITING_APPROVAL }
            while (found == null) {
                delay(500)
                found = resources.workflows.history(definition.id).firstOrNull { it.phase == WorkflowRunPhase.WAITING_APPROVAL }
            }
            found
        }
        val taskId = requireNotNull(waiting.taskId)
        val ticket = withTimeout(30_000) {
            resources.capabilities.pending().first { list ->
                list.any { it.address.task.taskId == taskId }
            }.first { it.address.task.taskId == taskId }
        }
        assertTrue(resources.capabilities.decide(ticket.address, true))
        val success = withTimeout(120_000) {
            var record = resources.workflows.history(definition.id).firstOrNull { it.id == waiting.id }
            while (record?.phase != WorkflowRunPhase.SUCCESS) {
                delay(500)
                record = resources.workflows.history(definition.id).firstOrNull { it.id == waiting.id }
            }
            record
        }
        assertEquals(WorkflowRunPhase.SUCCESS, success!!.phase)
        assertEquals(
            JsonValue.obj("sum" to JsonValue.integer(5)),
            (success.nodeStates.getValue("add") as WorkflowNodeState.Succeeded).value,
        )
        val consumed = app.workflowPlanning().list().single { it.id == plan.id }
        assertFalse(consumed.draft.enabled)
        assertEquals(1, resources.workflows.history(definition.id).count { it.id == waiting.id })
        assertEquals(listOf(waiting.id), resources.workflows.history(definition.id).map { it.id })
        assertEquals(plan.nextAt!!.toEpochMilli(), requireNotNull(consumed.lastAt).toEpochMilli())
        assertNull(consumed.nextAt)
        val staleWake = app.runScheduledWork(
            ScheduledWorkRequest(
                ScheduleId.parse(MainWorkflowSchedules.PREFIX + Digests.sha256HexUtf8(plan.id)),
                OccurrenceNo(plan.nextAt!!.toEpochMilli()),
            ),
        )
        assertEquals(ScheduledWorkOutcome.Done, staleWake)
        assertEquals(1, resources.workflows.history(definition.id).count { it.id == waiting.id })
    }

    @Test
    fun staleOccurrenceAndDisabledPlanCreateNoTask() = runBlocking {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        val app = context.applicationContext as DstuApplication
        val resources = app.runtime()
        val zone = ZoneId.systemDefault()
        val now = Instant.now().atZone(zone).withSecond(0).withNano(0)
        val due = now.plusMinutes(2).toInstant()
        val marker = UUID.randomUUID().toString().take(8)
        val definition = resources.workflows.definitions.create(
            WorkflowDraft(
                "S325 stale $marker",
                "",
                WorkflowGraph(
                    nodes = listOf(
                        WorkflowNode("schedule", "schedule", WorkflowAction.Trigger(WorkflowTrigger.SCHEDULE)),
                        WorkflowNode(
                            "add",
                            "add",
                            WorkflowAction.Tool(
                                "builtin-script_add",
                                mapOf(
                                    "a" to WorkflowValue.Literal(JsonValue.integer(2)),
                                    "b" to WorkflowValue.Literal(JsonValue.integer(3)),
                                ),
                            ),
                        ),
                    ),
                    edges = listOf(WorkflowEdge("schedule", "add")),
                ),
                true,
            ),
            Instant.now(),
        )
        val plan = app.workflowPlanning().create(
            WorkflowPlanDraft(
                definition.id,
                "schedule",
                AutomationSchedule(
                    kind = AutomationScheduleKind.ONCE,
                    time = "%02d:%02d".format(due.atZone(zone).hour, due.atZone(zone).minute),
                    date = due.atZone(zone).toLocalDate().toString(),
                ),
                AutomationCatchUp.RUN_ONCE,
                true,
            ),
            now.toInstant(),
        )
        val staleId = MainWorkflowSchedules.PREFIX + Digests.sha256HexUtf8(plan.id)
        val staleOccurrence = requireNotNull(plan.nextAt).toEpochMilli()
        val pendingBefore: Set<com.deepstudent.services.runtime.api.CapabilityAddress> =
            resources.capabilities.pending().first().map { it.address }.toSet()
        val disabled = app.workflowPlanning().update(
            plan.id,
            plan.revision,
            plan.draft.copy(enabled = false),
            Instant.now(),
        )
        assertFalse(disabled.draft.enabled)
        assertNull(disabled.nextAt)

        val outcome = app.runScheduledWork(
            ScheduledWorkRequest(
                ScheduleId.parse(staleId),
                OccurrenceNo(staleOccurrence),
            ),
        )
        assertEquals(ScheduledWorkOutcome.Done, outcome)
        assertTrue(resources.workflows.history(definition.id).isEmpty())
        val pendingAfter: Set<com.deepstudent.services.runtime.api.CapabilityAddress> =
            resources.capabilities.pending().first().map { it.address }.toSet()
        assertEquals(pendingBefore, pendingAfter)
        val after = app.workflowPlanning().list().single { it.id == plan.id }
        assertFalse(after.draft.enabled)
        assertNull(after.nextAt)
    }

    /**
     * The visible editor form itself must persist a durable plan and register real work; the title
     * being on screen is not evidence of a save. Disabling the graph then cancels that exact work.
     */
    @Test
    fun saveScheduleFromRealFormPersistsDurablePlanAndRealWork() = runBlocking {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        val app = context.applicationContext as DstuApplication
        val resources = app.runtime()
        val zone = ZoneId.systemDefault()
        val marker = UUID.randomUUID().toString().take(8)
        val name = "S325 form $marker"
        val saved = resources.workflows.definitions.create(
            WorkflowDraft(name, "", scheduledGraph(), true),
            Instant.now(),
        )
        val due = Instant.now().atZone(zone).plusMinutes(8)
        val dateText = due.toLocalDate().toString()
        val timeText = "%02d:%02d".format(due.hour, due.minute)
        val expectedNext = LocalDate.parse(dateText).atTime(LocalTime.parse(timeText)).atZone(zone).toInstant()
        val scheduler = RuntimeWorkScheduler(app)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            openWorkspace()
            clickInEditor("open-${saved.id}")
            waitForTag("workflow-schedule-title")
            compose.onNodeWithTag("schedule-kind-once").performScrollTo().assertIsDisplayed().performClick()
            waitForTag("schedule-date")
            compose.onNodeWithTag("schedule-date").performScrollTo().performTextReplacement(dateText)
            compose.onNodeWithTag("schedule-time").performScrollTo().performTextReplacement(timeText)
            compose.onNodeWithTag("schedule-catchup-skip").performScrollTo().performClick()
            scenario.onActivity { activity ->
                WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                    .hide(WindowInsetsCompat.Type.ime())
            }
            compose.onNodeWithTag("schedule-create").performScrollTo().performClick()

            val plan = awaitValue("durable plan saved by the real form") {
                app.workflowPlanning().list().singleOrNull { it.draft.workflowId == saved.id }
            }
            assertEquals("schedule", plan.draft.triggerId)
            assertTrue(plan.draft.enabled)
            assertEquals(AutomationScheduleKind.ONCE, plan.draft.schedule.kind)
            assertEquals(dateText, plan.draft.schedule.date)
            assertEquals(timeText, plan.draft.schedule.time)
            assertEquals(AutomationCatchUp.SKIP, plan.draft.catchUp)
            assertEquals(expectedNext, plan.nextAt)
            waitForTag("schedule-${plan.id}")

            val scheduleId = graphScheduleId(plan.id)
            val registered = awaitSnapshot(scheduler, scheduleId) { rows -> rows.count { !it.state.isFinished } == 1 }
            val active = registered.single { !it.state.isFinished }

            val disabled = app.workflowSchedules(resources).workflows.definitions.update(
                saved.id,
                saved.revision,
                saved.draft.copy(enabled = false),
                Instant.now(),
            )
            assertFalse(disabled.draft.enabled)
            val cancelled = awaitSnapshot(scheduler, scheduleId) { rows ->
                rows.any { it.workId == active.workId && it.state == WorkInfo.State.CANCELLED } &&
                    rows.none { !it.state.isFinished }
            }
            assertTrue(cancelled.any { it.workId == active.workId && it.state == WorkInfo.State.CANCELLED })

            val paused = app.workflowPlanning().list().single { it.id == plan.id }
            assertTrue(paused.draft.enabled)
            assertEquals(plan.nextAt, paused.nextAt)
            assertNull(paused.lastAt)
            assertTrue(resources.workflows.history(saved.id).isEmpty())

            app.workflowReplanVisible()
            val reconciled = scheduler.snapshot(scheduleId)
            assertTrue(reconciled.none { !it.state.isFinished })
            assertTrue(resources.workflows.history(saved.id).isEmpty())
            val stillPaused = app.workflowPlanning().list().single { it.id == plan.id }
            assertEquals(plan.nextAt, stillPaused.nextAt)
            assertNull(stillPaused.lastAt)
        }
    }

    /**
     * A still-enabled plan moved to a new slot must ignore the old wake token even when a virtual
     * clock puts the new slot deep into its SKIP lateness window. Removing the occurrence guard in
     * runGraphWorker would let `due` consume slot B as SKIP, so the durable row is the discriminator.
     */
    @Test
    fun stillEnabledRescheduledPlanIgnoresOldWakeToken() = runBlocking {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        val app = context.applicationContext as DstuApplication
        val resources = app.runtime()
        val zone = ZoneId.systemDefault()
        val base = Instant.now().atZone(zone).withSecond(0).withNano(0)
        val slotA = base.plusMinutes(7)
        val slotB = base.plusMinutes(9)
        val marker = UUID.randomUUID().toString().take(8)
        val definition = resources.workflows.definitions.create(
            WorkflowDraft("S325 old wake $marker", "", scheduledGraph(), true),
            base.toInstant(),
        )
        val scheduler = RuntimeWorkScheduler(app)
        val planning = app.workflowPlanning()
        val virtualNow = AtomicReference(base.toInstant())
        val staleWakeReceiver = MainWorkflowSchedules(
            app,
            resources.workflowPlans,
            resources.workflowRuns,
            scheduler,
        ) { virtualNow.get() }

        val created = planning.create(
            WorkflowPlanDraft(definition.id, "schedule", onceAt(slotA), AutomationCatchUp.SKIP, true),
            base.toInstant(),
        )
        assertEquals(slotA.toInstant(), created.nextAt)
        val scheduleId = graphScheduleId(created.id)
        val firstRows = awaitSnapshot(scheduler, scheduleId) { rows -> rows.count { !it.state.isFinished } == 1 }
        val firstWork = firstRows.single { !it.state.isFinished }

        val rescheduled = planning.update(
            created.id,
            created.revision,
            created.draft.copy(schedule = onceAt(slotB)),
            base.toInstant(),
        )
        assertEquals(slotB.toInstant(), rescheduled.nextAt)
        val rescheduledRows = awaitSnapshot(scheduler, scheduleId) { rows ->
            rows.any { it.workId == firstWork.workId && it.state == WorkInfo.State.CANCELLED } &&
                rows.count { !it.state.isFinished } == 1
        }
        val secondWork = rescheduledRows.single { !it.state.isFinished }
        assertTrue(secondWork.workId != firstWork.workId)

        val pendingBefore: Set<com.deepstudent.services.runtime.api.CapabilityAddress> =
            resources.capabilities.pending().first().map { it.address }.toSet()
        virtualNow.set(slotB.plusSeconds(180).toInstant())
        val outcome = staleWakeReceiver.runWorker(
            ScheduledWorkRequest(scheduleId, OccurrenceNo(slotA.toInstant().toEpochMilli())),
        )
        assertEquals(ScheduledWorkOutcome.Done, outcome)

        val untouched = planning.list().single { it.id == created.id }
        assertEquals(rescheduled.nextAt, untouched.nextAt)
        assertEquals(rescheduled.revision, untouched.revision)
        assertNull(untouched.lastAt)
        assertTrue(resources.workflows.history(definition.id).isEmpty())
        val pendingAfter: Set<com.deepstudent.services.runtime.api.CapabilityAddress> =
            resources.capabilities.pending().first().map { it.address }.toSet()
        assertEquals(pendingBefore, pendingAfter)

        planning.delete(created.id, untouched.revision)
        val afterDelete = awaitSnapshot(scheduler, scheduleId) { rows -> rows.none { !it.state.isFinished } }
        assertTrue(afterDelete.any { it.workId == secondWork.workId && it.state == WorkInfo.State.CANCELLED })
    }

    private fun scheduledGraph(): WorkflowGraph = WorkflowGraph(
        nodes = listOf(
            WorkflowNode("schedule", "schedule", WorkflowAction.Trigger(WorkflowTrigger.SCHEDULE)),
            WorkflowNode(
                "add",
                "add",
                WorkflowAction.Tool(
                    "builtin-script_add",
                    mapOf(
                        "a" to WorkflowValue.Literal(JsonValue.integer(2)),
                        "b" to WorkflowValue.Literal(JsonValue.integer(3)),
                    ),
                ),
            ),
        ),
        edges = listOf(WorkflowEdge("schedule", "add")),
    )

    private fun onceAt(slot: ZonedDateTime): AutomationSchedule = AutomationSchedule(
        kind = AutomationScheduleKind.ONCE,
        time = "%02d:%02d".format(slot.hour, slot.minute),
        date = slot.toLocalDate().toString(),
    )

    private fun graphScheduleId(planId: String): ScheduleId = ScheduleId.parse(MainWorkflowSchedules.PREFIX + Digests.sha256HexUtf8(planId))

    private suspend fun awaitSnapshot(
        scheduler: RuntimeWorkScheduler,
        scheduleId: ScheduleId,
        matches: (List<ScheduledWorkSnapshot>) -> Boolean,
    ): List<ScheduledWorkSnapshot> = withTimeoutOrNull(15_000) {
        var rows = scheduler.snapshot(scheduleId)
        while (!matches(rows)) {
            delay(50)
            rows = scheduler.snapshot(scheduleId)
        }
        rows
    } ?: error("Timed out waiting for WorkManager state of ${scheduleId.value}")

    private suspend fun <T : Any> awaitValue(label: String, probe: suspend () -> T?): T = withTimeoutOrNull(20_000) {
        var value = probe()
        while (value == null) {
            delay(50)
            value = probe()
        }
        value
    } ?: error("Timed out waiting for $label (schedule error=${hasTag("schedule-error")})")

    private fun hasTag(tag: String): Boolean =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun clickInEditor(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun openWorkspace() {
        waitForTag("workspace-open-workflows")
        val existing = compose.onAllNodesWithTag("workspace-tab-workflows").fetchSemanticsNodes(atLeastOneRootRequired = false)
        if (existing.isEmpty()) compose.onNodeWithTag("workspace-open-workflows").performClick()
        waitForTag("workspace-tab-workflows")
        compose.onNodeWithTag("workspace-tab-workflows").performClick()
    }

    private fun waitForTag(tag: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }

    private fun assertNull(value: Any?) {
        assertEquals(null, value)
    }
}
