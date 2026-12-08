package com.deepstudent.features.workflow.data.runs

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuErrorKind
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowOperations
import com.deepstudent.features.workflow.api.WorkflowRunInput
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowRunRecord
import com.deepstudent.features.workflow.api.WorkflowStore
import com.deepstudent.features.workflow.data.codec.WorkflowGraphCodec
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/** Submission/cancellation bridge owned by the App runtime; the data module never imports runtime. */
interface WorkflowRunTaskPort {
    suspend fun enqueue(runId: String, workflowId: String): String

    suspend fun cancel(taskId: String, generation: Long): Boolean
}

class SqlWorkflowRuns(
    private val database: SqlDatabase,
    override val definitions: WorkflowStore,
    private val clock: () -> Instant = Instant::now,
) : WorkflowOperations {
    private val schemaReady = AtomicBoolean(false)
    private val codec = WorkflowGraphCodec()
    private var taskPort: WorkflowRunTaskPort? = null

    fun bindTaskPort(port: WorkflowRunTaskPort) {
        taskPort = port
    }

    override fun tools(): List<String> = TOOLS

    override suspend fun run(workflowId: String, revision: Long): WorkflowRunRecord =
        start(workflowId, revision, WorkflowRunInput(com.deepstudent.features.workflow.api.WorkflowTrigger.MANUAL))

    suspend fun start(workflowId: String, revision: Long, input: WorkflowRunInput, occurrenceKey: String? = null): WorkflowRunRecord =
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            ensureSchema()
            val now = clock().toEpochMilli()
            val existing = occurrenceKey?.let { findByOccurrence(it) }
            if (existing != null) return@withContext existing
            val runId = insertQueued(workflowId, revision, input, occurrenceKey, now)
            enqueueAndBind(runId, workflowId)
            readRun(runId)?.toRecord() ?: error("workflow run disappeared")
        }

    private fun findByOccurrence(occurrenceKey: String): WorkflowRunRecord? = database.readSnapshot {
        query("SELECT id FROM workflow_runs WHERE occurrence_key=?", listOf(SqlValue.Text(occurrenceKey))) { it.text(0) }
            .singleOrNull()?.let(::readWorkflowRun)?.toRecord()
    }

    private fun insertQueued(workflowId: String, revision: Long, input: WorkflowRunInput, occurrenceKey: String?, now: Long): String {
        val runId = UUID.randomUUID().toString()
        database.transaction {
            val graph = query(
                "SELECT graph_json, enabled FROM workflow_graphs WHERE id=? AND revision=?",
                listOf(SqlValue.Text(workflowId), SqlValue.Integer(revision)),
            ) { it.text(0) to it.long(1) }.singleOrNull()
                ?: throw DstuException(
                    DstuError("WORKFLOW_REVISION_UNAVAILABLE", DstuErrorKind.CONFLICT, "workflow revision is unavailable"),
                )
            if (graph.second != 1L) {
                throw DstuException(DstuError("WORKFLOW_DISABLED", DstuErrorKind.CONFLICT, "workflow is disabled"))
            }
            val active = query(
                "SELECT COUNT(*) FROM workflow_runs WHERE workflow_id=? AND state IN ('QUEUED','RUNNING','WAITING_APPROVAL')",
                listOf(SqlValue.Text(workflowId)),
            ) { it.long(0) }.single()
            if (active != 0L) {
                throw DstuException(DstuError("WORKFLOW_RUN_ACTIVE", DstuErrorKind.CONFLICT, "workflow already has an active run"))
            }
            execute(
                """INSERT INTO workflow_runs(id,workflow_id,revision,trigger_kind,trigger_id,graph_json,occurrence_key,state,task_id,generation,created_at_ms,finished_at_ms,error_code)
                VALUES(?,?,?,?,?,?,?,?,NULL,0,?,NULL,NULL)
                """.trimIndent(),
                listOf(
                    SqlValue.Text(runId),
                    SqlValue.Text(workflowId),
                    SqlValue.Integer(revision),
                    SqlValue.Text(input.kind.name),
                    input.triggerId?.let(SqlValue::Text) ?: SqlValue.Null,
                    SqlValue.Text(graph.first),
                    occurrenceKey?.let(SqlValue::Text) ?: SqlValue.Null,
                    SqlValue.Text(WorkflowRunPhase.QUEUED.name),
                    SqlValue.Integer(now),
                ),
            )
        }
        return runId
    }

    private suspend fun enqueueAndBind(runId: String, workflowId: String) {
        val port = checkNotNull(taskPort) { "workflow task port is not bound" }
        val taskId = try {
            port.enqueue(runId, workflowId)
        } catch (cancelled: CancellationException) {
            settleEnqueueFailure(runId, cancelled = true)
            throw cancelled
        } catch (failure: Exception) {
            settleEnqueueFailure(runId, cancelled = false)
            throw failure
        }
        database.transaction {
            execute(
                "UPDATE workflow_runs SET task_id=? WHERE id=? AND task_id IS NULL",
                listOf(SqlValue.Text(taskId), SqlValue.Text(runId)),
            )
        }
    }

    private suspend fun settleEnqueueFailure(runId: String, cancelled: Boolean) = withContext(Dispatchers.IO) {
        val now = clock().toEpochMilli()
        database.transaction {
            if (cancelled) {
                execute(
                    "UPDATE workflow_runs SET state=?,finished_at_ms=? WHERE id=? AND state=?",
                    listOf(
                        SqlValue.Text(WorkflowRunPhase.CANCELLED.name),
                        SqlValue.Integer(now),
                        SqlValue.Text(runId),
                        SqlValue.Text(WorkflowRunPhase.QUEUED.name),
                    ),
                )
            } else {
                execute(
                    "UPDATE workflow_runs SET state=?,finished_at_ms=?,error_code=? WHERE id=? AND state=?",
                    listOf(
                        SqlValue.Text(WorkflowRunPhase.FAILED.name),
                        SqlValue.Integer(now),
                        SqlValue.Text("WORKFLOW_ENQUEUE_FAILED"),
                        SqlValue.Text(runId),
                        SqlValue.Text(WorkflowRunPhase.QUEUED.name),
                    ),
                )
            }
        }
    }

    override suspend fun cancel(runId: String): Boolean = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        ensureSchema()
        val now = clock().toEpochMilli()
        val row = database.transaction {
            val current = readWorkflowRun(runId) ?: return@transaction null
            if (current.phase.terminalPhase()) return@transaction null
            if (current.owner.generation == 0L) {
                execute(
                    "UPDATE workflow_runs SET state=?,finished_at_ms=? WHERE id=? AND state IN ('QUEUED','RUNNING','WAITING_APPROVAL') AND generation=0",
                    listOf(SqlValue.Text(WorkflowRunPhase.CANCELLED.name), SqlValue.Integer(now), SqlValue.Text(runId)),
                )
                readWorkflowRun(runId)
            } else {
                current
            }
        } ?: return@withContext false
        if (row.phase == WorkflowRunPhase.CANCELLED) return@withContext true
        val taskId = row.owner.taskId ?: return@withContext false
        val port = taskPort ?: return@withContext false
        if (row.owner.generation <= 0L) return@withContext false
        port.cancel(taskId, row.owner.generation)
    }

    override suspend fun history(workflowId: String): List<WorkflowRunRecord> = withContext(Dispatchers.IO) {
        ensureSchema()
        database.readSnapshot {
            query(
                "SELECT id FROM workflow_runs WHERE workflow_id=? ORDER BY created_at_ms DESC, id DESC LIMIT 50",
                listOf(SqlValue.Text(workflowId)),
            ) { it.text(0) }.mapNotNull { id -> readWorkflowRun(id)?.toRecord() }
        }
    }

    override fun observe(runId: String): Flow<WorkflowRunRecord?> = flow {
        while (currentCoroutineContext().isActive) {
            emit(database.readSnapshot { readWorkflowRun(runId) }?.toRecord())
            delay(25)
        }
    }.flowOn(Dispatchers.IO).distinctUntilChanged()

    suspend fun claimForExecution(runId: String, taskId: String, generation: Long): WorkflowClaim = withContext(Dispatchers.IO) {
        ensureSchema()
        database.transaction { claimWorkflowRun(runId, taskId, generation, clock().toEpochMilli()) }
    }

    suspend fun updateNode(runId: String, taskId: String, generation: Long, nodeId: String, state: WorkflowNodeState) =
        withContext(Dispatchers.IO) {
            ensureSchema()
            database.transaction {
                if (!ownsActiveRun(runId, taskId, generation)) return@transaction
                val encoded = encodeNode(state)
                execute(
                    """INSERT INTO workflow_run_nodes(run_id,node_id,state,value_json,code) VALUES(?,?,?,?,?)
                ON CONFLICT(run_id,node_id) DO UPDATE SET state=excluded.state,value_json=excluded.value_json,code=excluded.code
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(runId),
                        SqlValue.Text(nodeId),
                        SqlValue.Text(encoded.first),
                        encoded.second?.let(SqlValue::Text) ?: SqlValue.Null,
                        encoded.third?.let(SqlValue::Text) ?: SqlValue.Null,
                    ),
                )
            }
        }

    suspend fun updatePhase(runId: String, taskId: String, generation: Long, phase: WorkflowRunPhase) = withContext(Dispatchers.IO) {
        ensureSchema()
        database.transaction {
            if (!ownsActiveRun(runId, taskId, generation)) return@transaction
            execute(
                "UPDATE workflow_runs SET state=? WHERE id=? AND state NOT IN ('SUCCESS','FAILED','CANCELLED','INTERRUPTED')",
                listOf(SqlValue.Text(phase.name), SqlValue.Text(runId)),
            )
        }
    }

    suspend fun finish(runId: String, taskId: String, generation: Long, success: Boolean, code: String?): Boolean =
        withContext(Dispatchers.IO) {
            ensureSchema()
            val phase = if (success) WorkflowRunPhase.SUCCESS else WorkflowRunPhase.FAILED
            val now = clock().toEpochMilli()
            database.transaction {
                if (!ownsActiveRun(runId, taskId, generation)) return@transaction false
                execute(
                    "UPDATE workflow_runs SET state=?,finished_at_ms=?,error_code=? WHERE id=? AND state NOT IN ('SUCCESS','FAILED','CANCELLED','INTERRUPTED')",
                    listOf(
                        SqlValue.Text(phase.name),
                        SqlValue.Integer(now),
                        code?.let(SqlValue::Text) ?: SqlValue.Null,
                        SqlValue.Text(runId),
                    ),
                )
                recordWorkflowCompletion(runId, phase, now)
                true
            }
        }

    suspend fun finishCancelled(runId: String, taskId: String, generation: Long): Boolean = withContext(Dispatchers.IO) {
        ensureSchema()
        val now = clock().toEpochMilli()
        database.transaction {
            if (!ownsActiveRun(runId, taskId, generation)) return@transaction false
            execute(
                "UPDATE workflow_runs SET state=?,finished_at_ms=? WHERE id=? AND state NOT IN ('SUCCESS','FAILED','CANCELLED','INTERRUPTED')",
                listOf(SqlValue.Text(WorkflowRunPhase.CANCELLED.name), SqlValue.Integer(now), SqlValue.Text(runId)),
            )
            recordWorkflowCompletion(runId, WorkflowRunPhase.CANCELLED, now)
            true
        }
    }

    suspend fun finishInterrupted(runId: String, taskId: String, generation: Long): Boolean = withContext(Dispatchers.IO) {
        ensureSchema()
        val now = clock().toEpochMilli()
        database.transaction {
            if (!ownsActiveRun(runId, taskId, generation)) return@transaction false
            execute(
                "UPDATE workflow_runs SET state=?,finished_at_ms=? WHERE id=? AND state NOT IN ('SUCCESS','FAILED','CANCELLED','INTERRUPTED')",
                listOf(SqlValue.Text(WorkflowRunPhase.INTERRUPTED.name), SqlValue.Integer(now), SqlValue.Text(runId)),
            )
            true
        }
    }

    /** Startup recovery: never replays nodes; unknown active rows become INTERRUPTED. */
    suspend fun recoverOrphans(): Int = withContext(Dispatchers.IO) {
        ensureSchema()
        val now = clock().toEpochMilli()
        database.transaction {
            val ids = query(
                "SELECT id FROM workflow_runs WHERE state IN ('QUEUED','RUNNING','WAITING_APPROVAL')",
                emptyList(),
            ) { it.text(0) }
            ids.forEach { id ->
                execute(
                    "UPDATE workflow_runs SET state=?,finished_at_ms=? WHERE id=? AND state IN ('QUEUED','RUNNING','WAITING_APPROVAL')",
                    listOf(SqlValue.Text(WorkflowRunPhase.INTERRUPTED.name), SqlValue.Integer(now), SqlValue.Text(id)),
                )
            }
            ids.size
        }
    }

    fun graphFor(row: WorkflowRunRow): com.deepstudent.features.workflow.api.WorkflowGraph =
        codec.decode(JsonValue.parseObject(row.graphJson, "workflow graph"))

    suspend fun pendingCompletions(limit: Int = 50): List<WorkflowCompletionRow> = withContext(Dispatchers.IO) {
        ensureSchema()
        database.readSnapshot {
            readCompletionRows(
                """SELECT fact_id,task_id,generation,state,receipt,committed_at_ms FROM workflow_completions
                WHERE ack_consumers IS NULL ORDER BY committed_at_ms LIMIT ?
                """.trimIndent(),
                listOf(SqlValue.Integer(limit.toLong())),
            )
        }
    }

    suspend fun acknowledgeCompletion(consumerId: String, factId: String) = withContext(Dispatchers.IO) {
        ensureSchema()
        database.transaction {
            execute(
                "UPDATE workflow_completions SET ack_consumers=? WHERE fact_id=?",
                listOf(SqlValue.Text(consumerId), SqlValue.Text(factId)),
            )
        }
    }

    suspend fun findCompletion(taskId: String, generation: Long): WorkflowCompletionRow? = withContext(Dispatchers.IO) {
        ensureSchema()
        database.readSnapshot {
            readCompletionRows(
                """SELECT fact_id,task_id,generation,state,receipt,committed_at_ms FROM workflow_completions
                WHERE task_id=? AND generation=?
                """.trimIndent(),
                listOf(SqlValue.Text(taskId), SqlValue.Integer(generation)),
            ).singleOrNull()
        }
    }

    suspend fun readRun(runId: String): WorkflowRunRow? = withContext(Dispatchers.IO) {
        ensureSchema()
        database.readSnapshot { readWorkflowRun(runId) }
    }

    private fun ensureSchema() {
        if (schemaReady.get()) return
        ensureWorkflowRunSchema(database)
        schemaReady.set(true)
    }

    private fun WorkflowRunPhase.terminalPhase(): Boolean = name in TERMINAL_STATES

    private companion object {
        val TOOLS = listOf("builtin-script_add", "builtin-script_echo")
    }
}
