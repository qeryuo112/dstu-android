package com.deepstudent.app.scheduling.automation.ui

import com.deepstudent.app.runtime.automation.AutomationModelDraft
import com.deepstudent.features.workflow.api.AutomationDefinition
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationRun

/**
 * Narrow front-end port for automation definitions. The App wiring supplies the adapter;
 * UI code never reaches data, scheduler or dev routes directly.
 */
internal interface AutomationWorkspacePort {
    suspend fun list(): List<AutomationDefinition>

    suspend fun create(draft: AutomationDraft): AutomationDefinition

    suspend fun update(id: String, expectedVersion: Long, draft: AutomationDraft): AutomationDefinition

    suspend fun setEnabled(id: String, expectedVersion: Long, enabled: Boolean): AutomationDefinition

    suspend fun delete(id: String, expectedVersion: Long)

    suspend fun runNow(id: String, expectedVersion: Long)

    suspend fun listRuns(id: String): List<AutomationRun>

    suspend fun cancel(runId: String): Boolean

    suspend fun currentModel(): AutomationModelDraft?

    suspend fun confirmModel(draft: AutomationModelDraft)

    suspend fun clearModel()

    suspend fun isAuthorized(id: String, version: Long): Boolean

    suspend fun authorize(id: String, version: Long)
}
