package com.deepstudent.app.runtime.workflow

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowOperations
import com.deepstudent.features.workflow.data.SqlWorkflowStore
import com.deepstudent.features.workflow.data.plans.SqlWorkflowPlans
import com.deepstudent.features.workflow.data.runs.SqlWorkflowRuns
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission
import com.deepstudent.services.runtime.backend.RuntimeController

/**
 * Process-owned workflow runtime. Owns its local workflow database, its operations, and the
 * runtime handler/completion registration. Never replays node side effects across restarts.
 */
internal class MainWorkflowRuntime private constructor(
    private val database: SqlDatabase,
    val runs: SqlWorkflowRuns,
    val plans: SqlWorkflowPlans,
    val handler: MainWorkflowRunHandler,
    val completionSource: WorkflowRunCompletionSource,
) : AutoCloseable {
    val operations: WorkflowOperations get() = runs

    companion object {
        val KIND: TaskKind = TaskKind.parse("workflow.run")

        fun open(
            database: SqlDatabase,
            tools: com.deepstudent.app.runtime.tools.MainRuntimeTools,
            agent: com.deepstudent.app.runtime.automation.WorkflowAgentInvoker? = null,
        ): MainWorkflowRuntime {
            val store = SqlWorkflowStore(database)
            val runs = SqlWorkflowRuns(database, store)
            val plans = SqlWorkflowPlans(database)
            val handler = MainWorkflowRunHandler(runs, tools, agent)
            val source = WorkflowRunCompletionSource(runs)
            return MainWorkflowRuntime(database, runs, plans, handler, source)
        }
    }

    fun bind(controller: RuntimeController) {
        runs.bindTaskPort(
            WorkflowRuntimeTaskPort(
                submitTask = { runId ->
                    val handle = controller.submit(
                        TaskSubmission(
                            KIND,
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

    fun registrations(): WorkflowRuntimeRegistrations =
        WorkflowRuntimeRegistrations(mapOf(KIND to handler), mapOf(KIND to completionSource))

    suspend fun recover() {
        runs.recoverOrphans()
    }

    override fun close() {
        database.close()
    }
}

internal data class WorkflowRuntimeRegistrations(
    val handlers: Map<TaskKind, com.deepstudent.services.runtime.api.RuntimeTaskHandler>,
    val completionSources: Map<TaskKind, com.deepstudent.services.runtime.api.BusinessCompletionSource>,
)
