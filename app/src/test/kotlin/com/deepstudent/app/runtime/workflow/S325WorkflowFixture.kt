package com.deepstudent.app.runtime.workflow

import com.deepstudent.app.runtime.tools.MainRuntimeTools
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import com.deepstudent.features.workflow.data.SqlWorkflowStore
import com.deepstudent.features.workflow.data.runs.SqlWorkflowRuns
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.runtime.data.SqlCapabilityEpochStore
import com.deepstudent.services.runtime.data.SqlTaskLedger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Test-only composition of the real workflow store/runs, real runtime ledger/supervisor,
 * real capability broker and real MainRuntimeTools. Synthetic no-I/O add/echo only.
 */
internal class S325WorkflowFixture(private val root: File, agent: com.deepstudent.app.runtime.automation.WorkflowAgentInvoker? = null) :
    AutoCloseable {
    val workflowDb: SqlDatabase = DatabaseFactory.openLocal(File(root, "workflow.db"))
    val runtimeDb: SqlDatabase = DatabaseFactory.openLocal(File(root, "runtime.db"))
    private val chatDb: SqlDatabase = openChat(root)
    val ledger = SqlTaskLedger(runtimeDb, NoopLogger)
    private val epochs = SqlCapabilityEpochStore(chatDb)
    val broker = com.deepstudent.services.runtime.backend.CapabilityBroker(
        ledger,
        ledger,
        epochs,
        SystemWallClock,
        60_000,
    )
    val tools = MainRuntimeTools(broker, APP_UID)
    val store = SqlWorkflowStore(workflowDb)
    val runs = SqlWorkflowRuns(workflowDb, store)
    val kind: TaskKind = TaskKind.parse("workflow.run")
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Default)
    val supervisor: TaskSupervisor
    val controller: RuntimeController

    init {
        val handler = MainWorkflowRunHandler(runs, tools, agent)
        supervisor = TaskSupervisor(
            scope,
            ledger,
            LeaseManager(ledger, SystemWallClock, "s325-workflow-test", Duration.ofSeconds(30)),
            HandlerRegistry(
                mapOf(kind to handler),
                mapOf(kind to WorkflowRunCompletionSource(runs)),
            ),
            SystemWallClock,
            NoopLogger,
        )
        controller = RuntimeController(
            ledger,
            supervisor,
            TaskIdSource { TaskId.parse("task_${UUID.randomUUID()}") },
            SystemWallClock,
            pollMillis = 20,
        )
        runs.bindTaskPort(
            WorkflowRuntimeTaskPort(
                submitTask = { runId ->
                    val handle = controller.submit(
                        TaskSubmission(
                            kind,
                            JsonValue.obj("runId" to JsonValue.text(runId)),
                            dedupeKey = "workflow.run:$runId",
                        ),
                    )
                    handle.taskId.value
                },
                cancelTask = { taskId, generation ->
                    controller.cancelIfGeneration(TaskId.parse(taskId), generation) is RuntimeCancelResult.Requested
                },
            ),
        )
    }

    /** Simulates a process/scope stop: no durable user cancel request is set. */
    fun stopRuntimeScope() {
        job.cancel()
    }

    fun graph(): WorkflowGraph = WorkflowGraph(
        nodes = listOf(
            WorkflowNode("manual", "manual", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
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
            WorkflowNode(
                "echo",
                "echo",
                WorkflowAction.Extract(
                    com.deepstudent.features.workflow.api.WorkflowExtraction.Concat(
                        listOf(
                            WorkflowValue.Literal(JsonValue.text("sum=")),
                            WorkflowValue.NodeOutput("add"),
                        ),
                    ),
                ),
            ),
        ),
        edges = listOf(
            WorkflowEdge("manual", "add"),
            WorkflowEdge("add", "echo"),
        ),
    )

    fun createDefinition(): com.deepstudent.features.workflow.api.WorkflowDefinition = runBlocking {
        store.create(WorkflowDraft("ADD 2+3", "", graph(), true), Instant.now())
    }

    override fun close() {
        runBlocking { job.cancelAndJoin() }
        chatDb.close()
        runtimeDb.close()
        workflowDb.close()
        root.deleteRecursively()
    }

    private companion object {
        const val APP_UID = 10_123

        fun openChat(root: File): SqlDatabase {
            val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
                .first { File(it, "config/schema/final-lock.json").isFile }
            return DatabaseFactory.openShared(
                File(root, "chat_v2.db"),
                SharedDatabase.CHAT_V2,
                MigrationSource { project.resolve(it).readBytes() },
            )
        }
    }
}
