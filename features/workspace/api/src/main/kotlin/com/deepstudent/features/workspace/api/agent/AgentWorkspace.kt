package com.deepstudent.features.workspace.api.agent

import com.deepstudent.services.resources.api.WorkspaceFileVersion
import java.io.InputStream
import java.io.OutputStream

private val rootKeyPart = Regex("[A-Za-z0-9._:-]{1,128}")

/** A project selected by the trusted host for an account/session, not an operating-system path. */
data class WorkspaceRootKey(val owner: String, val rootId: String) {
    init {
        require(rootKeyPart.matches(owner) && rootKeyPart.matches(rootId)) { "invalid workspace root identity" }
    }
}

enum class WorkspaceProposalState { PENDING, APPLIED, CONFLICT, REJECTED, CANCELLED }

data class WorkspaceStagedContent(val size: Long, val sha256: String)

data class WorkspaceEditProposal(
    val id: String,
    val relativePath: String,
    val fileId: String,
    val expected: WorkspaceFileVersion?,
    val staged: WorkspaceStagedContent,
    val state: WorkspaceProposalState,
    val committed: WorkspaceFileVersion?,
)

/** The root is fixed by the host. This port cannot bind files, acknowledge or apply a proposal. */
fun interface WorkspaceProposalSubmission {
    suspend fun propose(relativePath: String, content: InputStream): WorkspaceEditProposal
}

/** Only the trusted host may give human decision code this separate port. IDs alone grant no access. */
interface WorkspaceProposalReview {
    fun get(proposalId: String): WorkspaceEditProposal?
    suspend fun readStaged(proposalId: String, output: OutputStream): WorkspaceEditProposal?
    suspend fun approve(proposalId: String): WorkspaceEditProposal?
    fun reject(proposalId: String): WorkspaceEditProposal?
    fun cancel(proposalId: String): WorkspaceEditProposal?
}

/** Trusted app composition only. No path, owner or review is chosen by model-side submission code. */
interface AgentWorkspace {
    fun containsRoot(root: WorkspaceRootKey): Boolean
    fun createRoot(root: WorkspaceRootKey)
    fun bindExisting(root: WorkspaceRootKey, relativePath: String, fileId: String)
    suspend fun readProjectRules(root: WorkspaceRootKey): String?
    fun submissions(root: WorkspaceRootKey): WorkspaceProposalSubmission
    fun review(root: WorkspaceRootKey): WorkspaceProposalReview
}
