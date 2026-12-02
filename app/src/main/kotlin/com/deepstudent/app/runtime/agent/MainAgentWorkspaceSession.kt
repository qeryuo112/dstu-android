package com.deepstudent.app.runtime.agent

import com.deepstudent.app.DstuApplication
import com.deepstudent.features.workspace.api.agent.AgentWorkspace
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalReview
import com.deepstudent.features.workspace.api.agent.WorkspaceRootKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun DstuApplication.agentWorkspace(sessionId: String): MainAgentWorkspaceSession {
    val root = chatWorkspaceRoot(sessionId)
    val storage = storage()
    val session = requireNotNull(storage.chatRepository.load(sessionId)?.session) { "chat session required" }
    require(session.id == sessionId && session.storage.deletedAt == null && session.persistStatus == "active") {
        "active chat session required"
    }
    return MainAgentWorkspaceSession(storage.agentWorkspace, root)
}

/** Host-only selection and review for a single validated conversation. Not a model tool. */
internal class MainAgentWorkspaceSession(private val workspace: AgentWorkspace, private val root: WorkspaceRootKey) {
    suspend fun isSelected(): Boolean = withContext(Dispatchers.IO) { workspace.containsRoot(root) }

    suspend fun select() = withContext(Dispatchers.IO) { workspace.createRoot(root) }

    suspend fun bindExisting(relativePath: String, fileId: String) = withContext(Dispatchers.IO) {
        workspace.bindExisting(root, relativePath, fileId)
    }

    fun review(): WorkspaceProposalReview = workspace.review(root)
}

internal fun chatWorkspaceRoot(sessionId: String) = WorkspaceRootKey(sessionId, "project")
