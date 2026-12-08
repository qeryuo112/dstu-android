package com.deepstudent.features.workflow.data.plans

import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowPlanDraft
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.data.SqlWorkflowStore
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

class SqlWorkflowPlansTest {
    private val root = Files.createTempDirectory("s325-plans").toFile()
    private val database: SqlDatabase = DatabaseFactory.openLocal(java.io.File(root, "workflow.db"))
    private val store = SqlWorkflowStore(database)
    private val zone = ZoneId.of("Asia/Shanghai")
    private val plans = SqlWorkflowPlans(database) { zone }
    private val now = Instant.parse("2026-12-07T00:00:00Z")

    @After
    fun cleanup() {
        database.close()
        root.deleteRecursively()
    }

    @Test
    fun savedPlanReopensPendingWithoutAdvancingAndAcknowledgeConsumesSlot() = runBlocking {
        val definition = store.create(draft(), now)
        val plan = plans.create(planDraft(definition.id), now)
        val reopened = SqlWorkflowPlans(database) { zone }

        val first = reopened.get(plan.id)
        assertNotNull(first)
        assertEquals(plan.revision, first!!.revision)
        val later = first.nextAt!!.plusSeconds(3600)
        val slot = reopened.due(plan.id, first.nextAt!!, later)
        assertNotNull(slot)
        assertEquals("graph-schedule:${plan.id}:${plan.revision}:${slot!!.scheduledFor.toEpochMilli()}", slot.occurrenceKey)
        val again = reopened.due(plan.id, first.nextAt!!, later)
        assertEquals(slot, again)

        assertTrue(reopened.acknowledge(slot))
        assertNull(reopened.due(plan.id, first.nextAt!!, later))
        assertFalse(reopened.acknowledge(slot))
    }

    @Test
    fun removedScheduleTriggerMakesDueHiddenAndKeepsNextFormat() = runBlocking {
        val definition = store.create(draft(), now)
        val plan = plans.create(planDraft(definition.id), now)
        val updated = store.update(
            definition.id,
            definition.revision,
            definition.draft.copy(
                graph = definition.draft.graph.copy(
                    nodes = definition.draft.graph.nodes.filterNot { it.id == "schedule" },
                    edges = emptyList(),
                ),
            ),
            now,
        )
        assertTrue(updated.revision > definition.revision)
        assertNull(plans.due(plan.id, plan.nextAt!!, now))
        val reopened = SqlWorkflowPlans(database) { zone }
        assertNull(reopened.due(plan.id, plan.nextAt!!, now))
    }

    @Test
    fun catchUpRunsEachSlotAndOnceCannotRepeat() = runBlocking {
        val definition = store.create(
            draft(trigger = WorkflowTrigger.SCHEDULE, schedule = interval5()),
            now,
        )
        val plan = plans.create(
            planDraft(definition.id, "schedule", interval5(), AutomationCatchUp.CATCH_UP_ALL),
            now,
        )
        var cursor = plan.nextAt!!
        var acknowledged = 0
        while (acknowledged < 6) {
            val slot = plans.due(plan.id, cursor, now.plusSeconds(30L * 60L)) ?: break
            assertTrue(plans.acknowledge(slot))
            cursor = slot.nextAt!!
            acknowledged++
        }
        assertEquals(6, acknowledged)
    }

    @Test
    fun lateSkipAcknowledgesOnceAndAdvancesToNextSlot() = runBlocking {
        val definition = store.create(draft(schedule = interval5()), now)
        val plan = plans.create(
            planDraft(definition.id, "schedule", interval5(), AutomationCatchUp.SKIP),
            now,
        )
        val late = plan.nextAt!!.plusSeconds(6L * 60L)
        val slot = plans.due(plan.id, plan.nextAt!!, late)
        assertNotNull(slot)
        assertTrue(slot!!.skipped)
        assertTrue(plans.acknowledge(slot))
        val after = plans.get(plan.id)!!
        assertEquals(plan.nextAt!!.toEpochMilli(), after.lastAt!!.toEpochMilli())
        assertTrue(after.skipped)
        assertTrue(after.nextAt!!.isAfter(plan.nextAt!!))
        assertNull(plans.due(plan.id, plan.nextAt!!, late))
        assertFalse(plans.acknowledge(slot))
    }

    @Test
    fun oncePlanConsumesAndCannotRepeat() = runBlocking {
        val schedule = AutomationSchedule(
            kind = AutomationScheduleKind.ONCE,
            time = "09:00",
            date = "2026-12-07",
        )
        val definition = store.create(draft(schedule = schedule), now)
        val plan = plans.create(planDraft(definition.id, "schedule", schedule, AutomationCatchUp.RUN_ONCE), now)
        val slot = plans.due(plan.id, plan.nextAt!!, plan.nextAt!!.plusSeconds(2L * 60L))
        assertNotNull(slot)
        assertFalse(slot!!.skipped)
        assertTrue(plans.acknowledge(slot))
        val consumed = plans.get(plan.id)!!
        assertFalse(consumed.draft.enabled)
        assertNull(consumed.nextAt)
        assertNull(plans.due(plan.id, plan.nextAt!!, plan.nextAt!!.plusSeconds(3600)))
        assertFalse(plans.acknowledge(slot))
    }

    @Test
    fun invalidPlanAndStaleRevisionAreRejected() = runBlocking {
        val definition = store.create(draft(), now)
        var rejected = false
        try {
            plans.create(planDraft(definition.id, "missing-trigger"), now)
        } catch (_: Exception) {
            rejected = true
        }
        assertTrue(rejected)

        rejected = false
        try {
            plans.create(planDraft(definition.id, "schedule", AutomationSchedule(kind = AutomationScheduleKind.DAILY, time = "99:99")), now)
        } catch (_: Exception) {
            rejected = true
        }
        assertTrue(rejected)

        val plan = plans.create(planDraft(definition.id), now)
        rejected = false
        try {
            plans.update(plan.id, plan.revision + 1, planDraft(definition.id, "schedule", catchUp = AutomationCatchUp.SKIP), now)
        } catch (_: Exception) {
            rejected = true
        }
        assertTrue(rejected)
        assertEquals(plan.revision, plans.get(plan.id)!!.revision)
    }

    @Test
    fun rawWeeklyDuplicateWeekdaysRejectedAndCatchUpEditKeepsCursor() = runBlocking {
        val definition = store.create(draft(schedule = interval5()), now)
        var rejected = false
        try {
            plans.create(
                planDraft(
                    definition.id,
                    "schedule",
                    AutomationSchedule(
                        kind = AutomationScheduleKind.WEEKLY,
                        time = "09:00",
                        weekdays = listOf(1, 1),
                    ),
                ),
                now,
            )
        } catch (_: Exception) {
            rejected = true
        }
        assertTrue("duplicate weekdays must be rejected before normalization", rejected)

        val plan = plans.create(planDraft(definition.id, "schedule", interval5(), AutomationCatchUp.RUN_ONCE), now)
        val next = plan.nextAt
        val edited = plans.update(
            plan.id,
            plan.revision,
            plan.draft.copy(catchUp = AutomationCatchUp.SKIP),
            now.plusSeconds(600),
        )
        assertEquals(next, edited.nextAt)
        assertEquals(plan.lastAt, edited.lastAt)

        val disabled = plans.update(
            edited.id,
            edited.revision,
            edited.draft.copy(enabled = false),
            now.plusSeconds(1200),
        )
        assertNull(disabled.nextAt)
        val reenabled = plans.update(
            disabled.id,
            disabled.revision,
            disabled.draft.copy(enabled = true),
            now.plusSeconds(1800),
        )
        assertNotNull(reenabled.nextAt)
    }

    @Test
    fun consumedOnceNeverRevivesOldSlot() = runBlocking {
        val schedule = AutomationSchedule(kind = AutomationScheduleKind.ONCE, time = "09:00", date = "2026-12-07")
        val definition = store.create(draft(schedule = schedule), now)
        val plan = plans.create(planDraft(definition.id, "schedule", schedule, AutomationCatchUp.RUN_ONCE), now)
        val slot = plans.due(plan.id, plan.nextAt!!, plan.nextAt!!.plusSeconds(120))!!
        assertTrue(plans.acknowledge(slot))
        val consumed = plans.get(plan.id)!!
        assertFalse(consumed.draft.enabled)
        assertNull(consumed.nextAt)

        val reenabled = plans.update(
            consumed.id,
            consumed.revision,
            consumed.draft.copy(enabled = true),
            now.plusSeconds(3600),
        )
        assertNull("consumed once must not revive the old slot", reenabled.nextAt)
    }

    private fun interval5() = AutomationSchedule(
        kind = AutomationScheduleKind.INTERVAL,
        intervalMinutes = 5,
    )

    private fun planDraft(
        workflowId: String,
        triggerId: String = "schedule",
        schedule: AutomationSchedule = AutomationSchedule(
            kind = AutomationScheduleKind.DAILY,
            time = "09:00",
        ),
        catchUp: AutomationCatchUp = AutomationCatchUp.RUN_ONCE,
    ) = WorkflowPlanDraft(workflowId, triggerId, schedule, catchUp, true)

    private fun draft(trigger: WorkflowTrigger = WorkflowTrigger.SCHEDULE, schedule: AutomationSchedule? = null): WorkflowDraft {
        schedule
        return WorkflowDraft(
            "计划图",
            "",
            WorkflowGraph(
                nodes = listOf(
                    WorkflowNode("manual", "manual", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                    WorkflowNode("schedule", "schedule", WorkflowAction.Trigger(WorkflowTrigger.SCHEDULE)),
                    WorkflowNode("add", "add", WorkflowAction.Tool("builtin-script_add", emptyMap())),
                ),
                edges = listOf(
                    WorkflowEdge("manual", "add"),
                    WorkflowEdge("schedule", "add"),
                ),
            ),
            true,
        )
    }
}
