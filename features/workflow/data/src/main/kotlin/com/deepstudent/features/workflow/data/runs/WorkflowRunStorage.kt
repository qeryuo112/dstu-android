package com.deepstudent.features.workflow.data.runs

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowRunRecord
import com.deepstudent.features.workflow.api.WorkflowRunTimes
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import java.time.Instant

data class WorkflowCompletionRow(
    val factId: String,
    val taskId: String,
    val generation: Long,
    val state: WorkflowRunPhase,
    val receipt: String,
    val committedAtMs: Long,
)

data class WorkflowRunIdentity(val id: String, val workflowId: String, val revision: Long)

data class WorkflowRunTriggerRef(val kind: WorkflowTrigger, val id: String?)

data class WorkflowRunOwnerRef(val taskId: String?, val generation: Long)

data class WorkflowRunRowTimes(val createdAtMs: Long, val finishedAtMs: Long?)

data class WorkflowRunRow(
    val identity: WorkflowRunIdentity,
    val trigger: WorkflowRunTriggerRef,
    val graphJson: String,
    val phase: WorkflowRunPhase,
    val owner: WorkflowRunOwnerRef,
    val times: WorkflowRunRowTimes,
    val code: String?,
    val nodeStates: Map<String, WorkflowNodeState>,
)

sealed interface WorkflowClaim {
    data class Claimed(val row: WorkflowRunRow) : WorkflowClaim

    data class CancelledBeforeBind(val row: WorkflowRunRow) : WorkflowClaim

    data object NotOwned : WorkflowClaim
}

internal val TERMINAL_STATES = setOf("SUCCESS", "FAILED", "CANCELLED", "INTERRUPTED")

internal fun ensureWorkflowRunSchema(database: SqlDatabase) {
    database.execute(
        """CREATE TABLE IF NOT EXISTS workflow_runs (id TEXT PRIMARY KEY NOT NULL, workflow_id TEXT NOT NULL,
        revision INTEGER NOT NULL, trigger_kind TEXT NOT NULL, trigger_id TEXT, graph_json TEXT NOT NULL,
        occurrence_key TEXT UNIQUE, state TEXT NOT NULL, task_id TEXT, generation INTEGER NOT NULL DEFAULT 0,
        created_at_ms INTEGER NOT NULL, finished_at_ms INTEGER, error_code TEXT)
        """.trimIndent(),
    )
    database.execute(
        """CREATE TABLE IF NOT EXISTS workflow_run_nodes (run_id TEXT NOT NULL, node_id TEXT NOT NULL,
        state TEXT NOT NULL, value_json TEXT, code TEXT, PRIMARY KEY(run_id,node_id))
        """.trimIndent(),
    )
    database.execute(
        """CREATE TABLE IF NOT EXISTS workflow_completions (fact_id TEXT PRIMARY KEY NOT NULL, task_id TEXT NOT NULL,
        generation INTEGER NOT NULL, state TEXT NOT NULL, receipt TEXT NOT NULL, committed_at_ms INTEGER NOT NULL,
        ack_consumers TEXT)
        """.trimIndent(),
    )
}

internal fun SqlReadOperations.readWorkflowRun(id: String): WorkflowRunRow? {
    val basic = query(
        """SELECT id,workflow_id,revision,trigger_kind,trigger_id,graph_json,state,task_id,generation,created_at_ms,finished_at_ms,error_code
        FROM workflow_runs WHERE id=?
        """.trimIndent(),
        listOf(SqlValue.Text(id)),
    ) { row ->
        WorkflowRunRow(
            identity = WorkflowRunIdentity(row.text(0), row.text(1), row.long(2)),
            trigger = WorkflowRunTriggerRef(
                WorkflowTrigger.valueOf(row.text(3)),
                if (row.isNull(4)) null else row.text(4),
            ),
            graphJson = row.text(5),
            phase = WorkflowRunPhase.valueOf(row.text(6)),
            owner = WorkflowRunOwnerRef(if (row.isNull(7)) null else row.text(7), row.long(8)),
            times = WorkflowRunRowTimes(row.long(9), if (row.isNull(10)) null else row.long(10)),
            code = if (row.isNull(11)) null else row.text(11),
            nodeStates = emptyMap(),
        )
    }.singleOrNull() ?: return null
    val nodes = query(
        "SELECT node_id,state,value_json,code FROM workflow_run_nodes WHERE run_id=? ORDER BY node_id",
        listOf(SqlValue.Text(id)),
    ) { row ->
        row.text(0) to decodeNode(row.text(1), if (row.isNull(2)) null else row.text(2), if (row.isNull(3)) null else row.text(3))
    }.toMap()
    return basic.copy(nodeStates = nodes)
}

internal fun WorkflowRunRow.toRecord(): WorkflowRunRecord = WorkflowRunRecord(
    id = identity.id,
    workflowId = identity.workflowId,
    revision = identity.revision,
    phase = phase,
    nodeStates = nodeStates,
    times = WorkflowRunTimes(
        Instant.ofEpochMilli(times.createdAtMs),
        times.finishedAtMs?.let(Instant::ofEpochMilli),
    ),
    code = code,
    taskId = owner.taskId?.let(TaskId::parse),
)

internal fun encodeNode(state: WorkflowNodeState): Triple<String, String?, String?> = when (state) {
    WorkflowNodeState.Running -> Triple("RUNNING", null, null)
    WorkflowNodeState.Skipped -> Triple("SKIPPED", null, null)
    is WorkflowNodeState.Succeeded -> Triple("SUCCEEDED", state.value.literal(), null)
    is WorkflowNodeState.Failed -> Triple("FAILED", null, state.code)
}

internal fun decodeNode(state: String, value: String?, code: String?): WorkflowNodeState = when (state) {
    "RUNNING" -> WorkflowNodeState.Running
    "SKIPPED" -> WorkflowNodeState.Skipped
    "SUCCEEDED" -> WorkflowNodeState.Succeeded(JsonValue.parse(checkNotNull(value)))
    else -> WorkflowNodeState.Failed(code ?: "WORKFLOW_NODE_FAILED")
}

internal fun SqlOperations.recordWorkflowCompletion(runId: String, phase: WorkflowRunPhase, now: Long) {
    val row = query(
        "SELECT task_id,generation FROM workflow_runs WHERE id=?",
        listOf(SqlValue.Text(runId)),
    ) { (if (it.isNull(0)) null else it.text(0)) to it.long(1) }.singleOrNull() ?: return
    val taskId = row.first ?: return
    val generation = row.second
    if (generation <= 0L) return
    execute(
        """INSERT INTO workflow_completions(fact_id,task_id,generation,state,receipt,committed_at_ms,ack_consumers)
        VALUES(?,?,?,?,?,?,NULL) ON CONFLICT(fact_id) DO NOTHING
        """.trimIndent(),
        listOf(
            SqlValue.Text("workflow:$runId:$generation"),
            SqlValue.Text(taskId),
            SqlValue.Integer(generation),
            SqlValue.Text(phase.name),
            SqlValue.Text(runId),
            SqlValue.Integer(now),
        ),
    )
}

internal fun SqlReadOperations.ownsActiveRun(runId: String, taskId: String, generation: Long): Boolean {
    val row = query(
        "SELECT task_id,generation,state FROM workflow_runs WHERE id=?",
        listOf(SqlValue.Text(runId)),
    ) { Triple(if (it.isNull(0)) null else it.text(0), it.long(1), it.text(2)) }.singleOrNull() ?: return false
    return row.first == taskId && row.second == generation && row.third !in TERMINAL_STATES
}

internal fun SqlReadOperations.readCompletionRows(sql: String, args: List<SqlValue>): List<WorkflowCompletionRow> =
    query(sql, args) { row ->
        WorkflowCompletionRow(
            factId = row.text(0),
            taskId = row.text(1),
            generation = row.long(2),
            state = WorkflowRunPhase.valueOf(row.text(3)),
            receipt = row.text(4),
            committedAtMs = row.long(5),
        )
    }

internal fun SqlReadOperations.readPendingCompletions(limit: Int): List<WorkflowCompletionRow> = readCompletionRows(
    """SELECT fact_id,task_id,generation,state,receipt,committed_at_ms FROM workflow_completions
    WHERE ack_consumers IS NULL ORDER BY committed_at_ms LIMIT ?
    """.trimIndent(),
    listOf(SqlValue.Integer(limit.toLong())),
)

internal fun SqlReadOperations.readCompletion(taskId: String, generation: Long): WorkflowCompletionRow? = readCompletionRows(
    """SELECT fact_id,task_id,generation,state,receipt,committed_at_ms FROM workflow_completions
    WHERE task_id=? AND generation=?
    """.trimIndent(),
    listOf(SqlValue.Text(taskId), SqlValue.Integer(generation)),
).singleOrNull()

internal fun SqlOperations.acknowledgeCompletionRow(consumerId: String, factId: String) {
    execute(
        "UPDATE workflow_completions SET ack_consumers=? WHERE fact_id=?",
        listOf(SqlValue.Text(consumerId), SqlValue.Text(factId)),
    )
}

internal fun SqlOperations.claimWorkflowRun(runId: String, taskId: String, generation: Long, now: Long): WorkflowClaim {
    val row = readWorkflowRun(runId) ?: return WorkflowClaim.NotOwned
    if (row.phase == WorkflowRunPhase.CANCELLED && row.owner.generation == 0L) {
        execute(
            "UPDATE workflow_runs SET task_id=?, generation=? WHERE id=? AND state=? AND generation=0",
            listOf(
                SqlValue.Text(taskId),
                SqlValue.Integer(generation),
                SqlValue.Text(runId),
                SqlValue.Text(WorkflowRunPhase.CANCELLED.name),
            ),
        )
        recordWorkflowCompletion(runId, WorkflowRunPhase.CANCELLED, now)
        return WorkflowClaim.CancelledBeforeBind(checkNotNull(readWorkflowRun(runId)))
    }
    if (row.phase != WorkflowRunPhase.QUEUED || row.owner.generation != 0L) return WorkflowClaim.NotOwned
    if (row.owner.taskId != null && row.owner.taskId != taskId) return WorkflowClaim.NotOwned
    execute(
        "UPDATE workflow_runs SET state=?, task_id=?, generation=? WHERE id=? AND state=? AND generation=0",
        listOf(
            SqlValue.Text(WorkflowRunPhase.RUNNING.name),
            SqlValue.Text(taskId),
            SqlValue.Integer(generation),
            SqlValue.Text(runId),
            SqlValue.Text(WorkflowRunPhase.QUEUED.name),
        ),
    )
    return WorkflowClaim.Claimed(checkNotNull(readWorkflowRun(runId)))
}
