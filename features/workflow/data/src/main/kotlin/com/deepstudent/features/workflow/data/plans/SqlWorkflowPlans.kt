package com.deepstudent.features.workflow.data.plans

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuErrorKind
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowPlan
import com.deepstudent.features.workflow.api.WorkflowPlanDraft
import com.deepstudent.features.workflow.api.WorkflowPlanSlot
import com.deepstudent.features.workflow.backend.schedule.AutomationCalendar
import com.deepstudent.features.workflow.backend.schedule.AutomationDue
import com.deepstudent.features.workflow.data.automation.AutomationScheduleCodec
import com.deepstudent.features.workflow.data.codec.WorkflowGraphCodec
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Local schedule plans over the process-owned workflow.db. Never touches desktop automation tables. */
class SqlWorkflowPlans(private val database: SqlDatabase, private val zone: () -> ZoneId = ZoneId::systemDefault) {
    private val schemaReady = AtomicBoolean(false)
    private val codec = WorkflowGraphCodec()

    suspend fun list(): List<WorkflowPlan> = withContext(Dispatchers.IO) {
        ensureSchema()
        database.readSnapshot {
            query("SELECT id FROM workflow_plans ORDER BY workflow_id, trigger_id", emptyList()) { it.text(0) }
                .mapNotNull { readPlan(it)?.toPublic() }
        }
    }

    suspend fun get(id: String): WorkflowPlan? = withContext(Dispatchers.IO) {
        ensureSchema()
        database.readSnapshot { readPlan(id)?.toPublic() }
    }

    suspend fun create(draft: WorkflowPlanDraft, now: Instant): WorkflowPlan = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        active.ensureActive()
        ensureSchema()
        val created = database.transaction {
            active.ensureActive()
            requireScheduleTrigger(draft.workflowId, draft.triggerId)
            AutomationCalendar.validate(draft.schedule, now, zone())
            val normalized = AutomationCalendar.normalize(draft.schedule)
            val next = nextWhenEnabled(draft.enabled, normalized, now)
            val id = UUID.randomUUID().toString()
            execute(
                """INSERT INTO workflow_plans(id,workflow_id,trigger_id,revision,enabled,schedule_json,catch_up,next_at_ms,last_at_ms,last_skipped)
                VALUES(?,?,?,?,?,?,?,?,NULL,0)
                """.trimIndent(),
                listOf(
                    text(id),
                    text(draft.workflowId),
                    text(draft.triggerId),
                    SqlValue.Integer(1L),
                    SqlValue.Integer(if (draft.enabled) 1L else 0L),
                    text(AutomationScheduleCodec.encode(normalized)),
                    text(draft.catchUp.name),
                    next?.let { SqlValue.Integer(it.toEpochMilli()) } ?: SqlValue.Null,
                ),
            )
            active.ensureActive()
            checkNotNull(readPlan(id)).toPublic()
        }
        created
    }

    suspend fun update(id: String, expectedRevision: Long, draft: WorkflowPlanDraft, now: Instant): WorkflowPlan =
        withContext(Dispatchers.IO) {
            val active = currentCoroutineContext()
            active.ensureActive()
            ensureSchema()
            database.transaction {
                active.ensureActive()
                val current = readPlan(id) ?: planNotFound()
                if (current.state.revision != expectedRevision) planConflict()
                if (current.identity.workflowId != draft.workflowId || current.identity.triggerId != draft.triggerId) {
                    planInvalid("identity")
                }
                requireScheduleTrigger(draft.workflowId, draft.triggerId)
                AutomationCalendar.validate(draft.schedule, now, zone())
                val normalized = AutomationCalendar.normalize(draft.schedule)
                val next = resolveUpdatedNext(current, normalized, draft, now)
                executeUpdate(id, expectedRevision, normalized, draft, next)
                active.ensureActive()
                checkNotNull(readPlan(id)).toPublic()
            }
        }

    private fun resolveUpdatedNext(current: PlanRow, normalized: AutomationSchedule, draft: WorkflowPlanDraft, now: Instant): Instant? {
        val currentSchedule = AutomationScheduleCodec.decode(current.state.scheduleJson)
        if (normalized != currentSchedule) return nextWhenEnabled(draft.enabled, normalized, now)
        if (draft.enabled == current.state.enabled) return current.state.nextAt
        if (!draft.enabled) return null
        if (isConsumedOnce(currentSchedule, current.state)) return null
        return current.state.nextAt ?: nextWhenEnabled(true, normalized, now)
    }

    private fun isConsumedOnce(schedule: AutomationSchedule, state: PlanState): Boolean =
        !state.enabled && state.nextAt == null && schedule.kind == AutomationScheduleKind.ONCE && state.lastAt != null

    private fun SqlOperations.executeUpdate(
        id: String,
        expectedRevision: Long,
        normalized: AutomationSchedule,
        draft: WorkflowPlanDraft,
        next: Instant?,
    ) {
        execute(
            """UPDATE workflow_plans SET revision=?, enabled=?, schedule_json=?, catch_up=?, next_at_ms=?
            WHERE id=? AND revision=?
            """.trimIndent(),
            listOf(
                SqlValue.Integer(Math.addExact(expectedRevision, 1L)),
                SqlValue.Integer(if (draft.enabled) 1L else 0L),
                text(AutomationScheduleCodec.encode(normalized)),
                text(draft.catchUp.name),
                next?.let { SqlValue.Integer(it.toEpochMilli()) } ?: SqlValue.Null,
                text(id),
                SqlValue.Integer(expectedRevision),
            ),
        )
    }

    suspend fun delete(id: String, expectedRevision: Long): Unit = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        active.ensureActive()
        ensureSchema()
        database.transaction {
            active.ensureActive()
            val current = readPlan(id) ?: planNotFound()
            if (current.state.revision != expectedRevision) planConflict()
            execute(
                "DELETE FROM workflow_plans WHERE id=? AND revision=?",
                listOf(text(id), SqlValue.Integer(expectedRevision)),
            )
        }
    }

    /** Read-only graph snapshot check reused by replan: graph exists, enabled, trigger is SCHEDULE. */
    suspend fun eligible(id: String): Boolean = withContext(Dispatchers.IO) {
        ensureSchema()
        database.readSnapshot {
            val plan = readPlan(id) ?: return@readSnapshot false
            val graph = readGraph(plan.identity.workflowId) ?: return@readSnapshot false
            graph.enabled && hasScheduleTrigger(graph.graph, plan.identity.triggerId)
        }
    }

    suspend fun due(id: String, expectedAt: Instant, now: Instant): WorkflowPlanSlot? = withContext(Dispatchers.IO) {
        ensureSchema()
        database.readSnapshot {
            val plan = readPlan(id) ?: return@readSnapshot null
            if (!plan.state.enabled) return@readSnapshot null
            if (plan.state.nextAt != expectedAt) return@readSnapshot null
            val graph = readGraph(plan.identity.workflowId) ?: return@readSnapshot null
            if (!graph.enabled) return@readSnapshot null
            if (!hasScheduleTrigger(graph.graph, plan.identity.triggerId)) return@readSnapshot null
            val schedule = AutomationScheduleCodec.decode(plan.state.scheduleJson)
            val due = AutomationDue.plan(schedule, plan.state.catchUp, expectedAt, now, zone())
            val slot = due.slots.firstOrNull() ?: return@readSnapshot null
            val next = nextAfterSlot(schedule, plan.state.catchUp, slot.instant, due.next)
            WorkflowPlanSlot(
                plan = plan.toPublic(),
                graphRevision = graph.revision,
                scheduledFor = slot.instant,
                nextAt = next,
                skipped = slot.disposition == com.deepstudent.features.workflow.backend.schedule.AutomationDisposition.SKIP,
                occurrenceKey = "graph-schedule:$id:${plan.state.revision}:${slot.instant.toEpochMilli()}",
            )
        }
    }

    suspend fun acknowledge(slot: WorkflowPlanSlot): Boolean = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        active.ensureActive()
        ensureSchema()
        database.transaction {
            active.ensureActive()
            val plan = readPlan(slot.plan.id) ?: return@transaction false
            val matches = plan.state.revision == slot.plan.revision &&
                plan.state.enabled &&
                plan.state.nextAt == slot.plan.nextAt
            if (!matches) return@transaction false
            val consume = plan.state.scheduleJson.let(AutomationScheduleCodec::decode).kind == AutomationScheduleKind.ONCE
            execute(
                "UPDATE workflow_plans SET revision=?, enabled=?, next_at_ms=?, last_at_ms=?, last_skipped=? WHERE id=? AND revision=?",
                listOf(
                    SqlValue.Integer(Math.addExact(plan.state.revision, 1L)),
                    SqlValue.Integer(if (consume) 0L else 1L),
                    slot.nextAt?.let { SqlValue.Integer(it.toEpochMilli()) } ?: SqlValue.Null,
                    SqlValue.Integer(slot.scheduledFor.toEpochMilli()),
                    SqlValue.Integer(if (slot.skipped) 1L else 0L),
                    text(plan.identity.id),
                    SqlValue.Integer(plan.state.revision),
                ),
            )
            true
        }
    }

    private fun nextAfterSlot(schedule: AutomationSchedule, catchUp: AutomationCatchUp, slot: Instant, batchNext: Instant?): Instant? {
        if (schedule.kind == AutomationScheduleKind.ONCE) return null
        return if (catchUp == AutomationCatchUp.CATCH_UP_ALL) {
            AutomationCalendar.next(schedule, slot, zone())
        } else {
            batchNext
        }
    }

    private fun nextWhenEnabled(enabled: Boolean, schedule: AutomationSchedule, now: Instant): Instant? =
        if (enabled) AutomationCalendar.next(schedule, now, zone()) else null

    private class GraphRow(val graph: WorkflowGraph, val enabled: Boolean, val revision: Long)

    private fun SqlReadOperations.readGraph(workflowId: String): GraphRow? = query(
        "SELECT graph_json,enabled,revision FROM workflow_graphs WHERE id=?",
        listOf(text(workflowId)),
    ) { row ->
        GraphRow(codec.decode(JsonValue.parseObject(row.text(0), "workflow graph")), row.long(1) == 1L, row.long(2))
    }.singleOrNull()

    private fun SqlReadOperations.requireScheduleTrigger(workflowId: String, triggerId: String): GraphRow {
        val graph = readGraph(workflowId) ?: planInvalid("workflow")
        if (!hasScheduleTrigger(graph.graph, triggerId)) planInvalid("trigger")
        return graph
    }

    private fun hasScheduleTrigger(graph: WorkflowGraph, triggerId: String): Boolean = graph.nodes.any { node ->
        node.id == triggerId &&
            (node.action as? WorkflowAction.Trigger)?.kind == com.deepstudent.features.workflow.api.WorkflowTrigger.SCHEDULE
    }

    private data class PlanIdentity(val id: String, val workflowId: String, val triggerId: String)

    private data class PlanState(
        val revision: Long,
        val enabled: Boolean,
        val scheduleJson: String,
        val catchUp: AutomationCatchUp,
        val nextAt: Instant?,
        val lastAt: Instant?,
        val skipped: Boolean,
    )

    private class PlanRow(val identity: PlanIdentity, val state: PlanState) {
        fun toPublic(): WorkflowPlan = WorkflowPlan(
            id = identity.id,
            revision = state.revision,
            draft = WorkflowPlanDraft(
                workflowId = identity.workflowId,
                triggerId = identity.triggerId,
                schedule = AutomationScheduleCodec.decode(state.scheduleJson),
                catchUp = state.catchUp,
                enabled = state.enabled,
            ),
            nextAt = state.nextAt,
            lastAt = state.lastAt,
            skipped = state.skipped,
        )
    }

    private fun SqlReadOperations.readPlan(id: String): PlanRow? = query(
        """SELECT id,workflow_id,trigger_id,revision,enabled,schedule_json,catch_up,next_at_ms,last_at_ms,last_skipped
        FROM workflow_plans WHERE id=?
        """.trimIndent(),
        listOf(text(id)),
    ) { row -> planRow(row) }.singleOrNull()

    private fun planRow(row: SqlRow): PlanRow = PlanRow(
        PlanIdentity(row.text(0), row.text(1), row.text(2)),
        PlanState(
            revision = row.long(3),
            enabled = row.long(4) == 1L,
            scheduleJson = row.text(5),
            catchUp = AutomationCatchUp.valueOf(row.text(6)),
            nextAt = if (row.isNull(7)) null else Instant.ofEpochMilli(row.long(7)),
            lastAt = if (row.isNull(8)) null else Instant.ofEpochMilli(row.long(8)),
            skipped = row.long(9) == 1L,
        ),
    )

    private fun ensureSchema() {
        if (schemaReady.get()) return
        database.execute(
            """CREATE TABLE IF NOT EXISTS workflow_plans (id TEXT PRIMARY KEY NOT NULL, workflow_id TEXT NOT NULL,
            trigger_id TEXT NOT NULL, revision INTEGER NOT NULL CHECK(revision > 0), enabled INTEGER NOT NULL CHECK(enabled IN (0,1)),
            schedule_json TEXT NOT NULL, catch_up TEXT NOT NULL, next_at_ms INTEGER, last_at_ms INTEGER,
            last_skipped INTEGER NOT NULL DEFAULT 0, UNIQUE(workflow_id, trigger_id))
            """.trimIndent(),
        )
        schemaReady.set(true)
    }

    private fun planInvalid(field: String): Nothing = throw DstuException(
        DstuError("WORKFLOW_PLAN_INVALID", DstuErrorKind.VALIDATION, "workflow plan is invalid", mapOf("field" to field)),
    )

    private fun planNotFound(): Nothing = throw DstuException(
        DstuError.notFound("WORKFLOW_PLAN_NOT_FOUND", "workflow plan not found"),
    )

    private fun planConflict(): Nothing = throw DstuException(
        DstuError.conflict("WORKFLOW_PLAN_CONFLICT", "workflow plan revision does not match"),
    )

    private fun text(value: String): SqlValue = SqlValue.Text(value)
}
