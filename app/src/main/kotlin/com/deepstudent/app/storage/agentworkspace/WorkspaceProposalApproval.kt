package com.deepstudent.app.storage.agentworkspace

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workspace.api.agent.WorkspaceEditProposal
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalState
import com.deepstudent.features.workspace.api.agent.WorkspaceRootKey
import com.deepstudent.features.workspace.backend.agent.WorkspaceProposalTarget
import com.deepstudent.features.workspace.data.agent.WorkspaceProposalBytes
import com.deepstudent.services.resources.api.WorkspaceFileVersion
import com.deepstudent.services.resources.api.workspaceVersion
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.util.UUID

internal class WorkspaceProposalApproval(
    private val files: SqlAttachmentRepository,
    private val staged: WorkspaceProposalBytes,
    private val ledger: () -> WorkspaceProposalLedger,
) {
    suspend fun approve(root: WorkspaceRootKey, stored: StoredWorkspaceProposal): WorkspaceEditProposal? {
        val proposal = stored.snapshot
        if (proposal.state != WorkspaceProposalState.PENDING) return proposal
        val committed = try {
            publish(root, stored)
        } catch (decision: WorkspaceDecisionChanged) {
            return decision.current
        } catch (_: WorkspaceBindingChanged) {
            return conflict(root, proposal.id)
        } catch (failure: DstuException) {
            if (failure.error.code != "RESOURCE_CONFLICT" && failure.error.code != "ATTACHMENT_NOT_FOUND") throw failure
            return conflict(root, proposal.id)
        }
        return proposal.copy(state = WorkspaceProposalState.APPLIED, committed = committed)
    }

    private suspend fun publish(root: WorkspaceRootKey, stored: StoredWorkspaceProposal): WorkspaceFileVersion {
        val proposal = stored.snapshot
        val target = WorkspaceProposalTarget(proposal.fileId, proposal.expected, stored.mediaType)
        var committed: WorkspaceFileVersion? = null
        try {
            staged.open(UUID.fromString(proposal.id)).use { input ->
                committed = files.writeWithWorkspaceReceipt(
                    target.writeRequest(proposal.relativePath, proposal.staged.size),
                    input,
                    expectedContentSha256 = proposal.staged.sha256,
                    checkProposal = { requirePublishable(root, stored) },
                ) { written -> recordApplied(root, proposal, written.workspaceVersion()) }.workspaceVersion()
            }
        } catch (failure: IOException) {
            // Closing the read-only staged stream cannot undo an already committed receipt.
            return committed ?: throw failure
        }
        return checkNotNull(committed)
    }

    private suspend fun conflict(root: WorkspaceRootKey, id: String): WorkspaceEditProposal? {
        val context = currentCoroutineContext()
        context.ensureActive()
        return ledger().finish(root, id, WorkspaceProposalState.CONFLICT)
    }
}
