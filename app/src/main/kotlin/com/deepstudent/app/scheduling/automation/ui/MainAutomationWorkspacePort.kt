package com.deepstudent.app.scheduling.automation.ui

import com.deepstudent.app.runtime.automation.AutomationModelDraft
import com.deepstudent.app.runtime.automation.MainAutomationModels
import com.deepstudent.app.scheduling.automation.MainAutomationSchedules
import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationRun
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Production front-end port: every call goes to the one a325 owner this process already runs, so the panel
 * shows real definitions, real runs and the real local model binding. It owns no state and opens nothing:
 * a missing model store still leaves creation, enable/disable, delete and notify runs working.
 */
internal class MainAutomationWorkspacePort(
    private val schedules: suspend () -> MainAutomationSchedules,
    private val models: suspend () -> MainAutomationModels?,
    private val logger: Logger,
) : AutomationWorkspacePort {

    override suspend fun list(): List<AutomationDefinition> = schedules().list()

    override suspend fun create(draft: AutomationDraft): AutomationDefinition = schedules().create(draft)

    override suspend fun update(id: String, expectedVersion: Long, draft: AutomationDraft): AutomationDefinition =
        schedules().update(id, expectedVersion, draft)

    /** The real toggle carries the bumped definition; a failed platform replan keeps the written row. */
    override suspend fun setEnabled(id: String, expectedVersion: Long, enabled: Boolean): AutomationDefinition =
        schedules().setEnabled(id, expectedVersion, enabled).definition

    override suspend fun delete(id: String, expectedVersion: Long) = schedules().delete(id, expectedVersion)

    /** Short durable start: the receipt is the run the process scope now owns, not the finished action. */
    override suspend fun runNow(id: String, expectedVersion: Long) {
        val runId = schedules().startNow(id, expectedVersion)
        log("start", id, "accepted", runId)
    }

    override suspend fun listRuns(id: String): List<AutomationRun> = schedules().listRuns(id)

    override suspend fun cancel(runId: String): Boolean = schedules().cancel(runId)

    override suspend fun currentModel(): AutomationModelDraft? = modelStore()?.current()

    /** Only this explicit action writes the local binding; it never grants a definition version. */
    override suspend fun confirmModel(draft: AutomationModelDraft) {
        val store = modelStore() ?: throw DstuException(DstuError.unavailable(MODEL_UNAVAILABLE, "no local model store"))
        store.saveConfirmed(draft)
        schedules().replanAll()
    }

    /** Drops only the local alias/binding; provider credentials stay in their own owner. */
    override suspend fun clearModel() {
        val store = modelStore() ?: throw DstuException(DstuError.unavailable(MODEL_UNAVAILABLE, "no local model store"))
        store.clear()
        schedules().replanAll()
    }

    override suspend fun isAuthorized(id: String, version: Long): Boolean {
        val store = models() ?: return false
        val definition = schedules().get(id) ?: return false
        if (definition.version != version || definition.draft.action != AutomationAction.AGENT_TURN) return false
        return store.modelForDefinition(id, version, definition.draft.agent?.modelId) != null
    }

    /**
     * Grants exactly the version the caller saw and nothing newer: the live definition is re-read first, so a
     * stale page writes no allowance. Success replans that definition; a refusal writes no grant.
     */
    override suspend fun authorize(id: String, version: Long) {
        val store = modelStore() ?: throw DstuException(DstuError.unavailable(MODEL_UNAVAILABLE, "no local model store"))
        val definition = schedules().get(id) ?: throw DstuException(DstuError.notFound(NOT_FOUND, "automation not found"))
        if (definition.version != version) throw DstuException(DstuError.conflict(VERSION_CONFLICT, "automation version does not match"))
        if (definition.draft.action !=
            AutomationAction.AGENT_TURN
        ) {
            throw DstuException(DstuError.validation(NOT_APPLICABLE, "not an agent turn"))
        }
        val granted = store.authorizeDefinition(id, version, definition.draft.agent?.modelId)
        if (!granted) throw DstuException(DstuError.unavailable(MODEL_UNAVAILABLE, "no confirmed model can run this version"))
        schedules().replan(id)
    }

    /** A brand-new process may have no binding file yet: the panel still reads that as "no model". */
    private suspend fun modelStore(): MainAutomationModels? = withContext(Dispatchers.IO) { models() }

    private suspend fun log(phase: String, id: String, state: String, runId: String) {
        withContext(Dispatchers.IO) {
            logger.info(
                "workflow.automation.workspace",
                com.deepstudent.core.common.json.JsonValue.obj(
                    "owner" to com.deepstudent.core.common.json.JsonValue.text("automation.workspace"),
                    "phase" to com.deepstudent.core.common.json.JsonValue.text(phase),
                    "state" to com.deepstudent.core.common.json.JsonValue.text(state),
                    "automationId" to com.deepstudent.core.common.json.JsonValue.text(id),
                    "runId" to com.deepstudent.core.common.json.JsonValue.text(runId),
                ),
            )
        }
    }

    private companion object {
        const val MODEL_UNAVAILABLE = "WORKFLOW_AGENT_MODEL_REQUIRED"
        const val NOT_FOUND = "AUTOMATION_NOT_FOUND"
        const val VERSION_CONFLICT = "AUTOMATION_VERSION_CONFLICT"
        const val NOT_APPLICABLE = "AUTOMATION_NOT_AGENT_TURN"
    }
}
