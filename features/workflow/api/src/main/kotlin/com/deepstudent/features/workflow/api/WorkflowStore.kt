package com.deepstudent.features.workflow.api

import java.time.Instant

data class WorkflowDraft(val name: String, val description: String, val graph: WorkflowGraph, val enabled: Boolean)

data class WorkflowDefinition(val id: String, val revision: Long, val draft: WorkflowDraft, val createdAt: Instant, val updatedAt: Instant)

interface WorkflowStore {
    suspend fun list(): List<WorkflowDefinition>

    suspend fun get(id: String): WorkflowDefinition?

    suspend fun create(draft: WorkflowDraft, at: Instant): WorkflowDefinition

    suspend fun update(id: String, expectedRevision: Long, draft: WorkflowDraft, at: Instant): WorkflowDefinition

    suspend fun delete(id: String, expectedRevision: Long)
}
