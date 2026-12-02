package com.deepstudent.app.storage.agentworkspace

import android.os.Binder
import android.os.Process
import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.workspace.api.agent.AgentWorkspace
import com.deepstudent.features.workspace.api.agent.WorkspaceEditProposal
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalReview
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalState
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalSubmission
import com.deepstudent.features.workspace.api.agent.WorkspaceRootKey
import com.deepstudent.features.workspace.backend.agent.WorkspaceProposalTarget
import com.deepstudent.features.workspace.backend.agent.requireWorkspacePath
import com.deepstudent.features.workspace.data.agent.WorkspaceProposalBytes
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.resources.api.WorkspaceFileIds
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** Call on an I/O thread while the owning storage lease is open; VFS is shared with SAF. */
internal class SqlAgentWorkspace(
    private val database: SqlDatabase,
    private val files: SqlAttachmentRepository,
    directory: File,
    private val appUid: Int,
    private val logger: Logger,
) : AgentWorkspace {
    private val ledger by lazy { WorkspaceProposalLedger(database) }
    private val staged = WorkspaceProposalBytes(directory)
    private val approvals = WorkspaceProposalApproval(files, staged) { ledger }

    override fun containsRoot(root: WorkspaceRootKey): Boolean {
        requireAppUid()
        return database.containsWorkspaceRoot(root)
    }

    override fun createRoot(root: WorkspaceRootKey) {
        requireAppUid()
        ledger.createRoot(root)
    }

    override fun bindExisting(root: WorkspaceRootKey, relativePath: String, fileId: String) {
        requireAppUid()
        val path = requireWorkspacePath(relativePath)
        require(WorkspaceFileIds.isOwned(fileId)) { "not an owned workspace file" }
        ledger.bindExisting(root, path, fileId) { files.stat(fileId) != null }
    }

    override suspend fun readProjectRules(root: WorkspaceRootKey): String? {
        requireAppUid()
        return readWorkspaceRules(files) { ledger.boundFile(root, it) }
    }

    override fun submissions(root: WorkspaceRootKey): WorkspaceProposalSubmission {
        requireAppUid()
        return WorkspaceProposalSubmission { path, input -> propose(root, path, input) }
    }

    override fun review(root: WorkspaceRootKey): WorkspaceProposalReview {
        requireAppUid()
        return Review(root)
    }

    private suspend fun propose(root: WorkspaceRootKey, relativePath: String, input: InputStream): WorkspaceEditProposal {
        requireAppUid()
        val context = currentCoroutineContext()
        val path = requireWorkspacePath(relativePath)
        val target = ledger.capture(root, path) { WorkspaceProposalTarget.capture(it, files::stat) }
        if (target.expected == null) {
            val name = path.substringAfterLast('/')
            require(name.isNotBlank() && name.length <= 240) { "invalid workspace display name" }
        }
        val id = UUID.randomUUID()
        return observed(root, id.toString(), "stage") {
            val bytes = staged.write(id, input) { context.ensureActive() }
            val proposal =
                WorkspaceEditProposal(id.toString(), path, target.id, target.expected, bytes, WorkspaceProposalState.PENDING, null)
            try {
                ledger.add(root, StoredWorkspaceProposal(proposal, target.mediaType)) { context.ensureActive() }
                proposal
            } catch (failure: Throwable) {
                staged.discardFailed(id, failure)
                throw failure
            }
        }
    }

    private inner class Review(private val root: WorkspaceRootKey) : WorkspaceProposalReview {
        override fun get(proposalId: String): WorkspaceEditProposal? {
            requireAppUid()
            return ledger.proposal(root, proposalId)?.snapshot
        }

        override suspend fun readStaged(proposalId: String, output: OutputStream): WorkspaceEditProposal? {
            val context = currentCoroutineContext()
            val proposal = get(proposalId) ?: return null
            staged.copyTo(UUID.fromString(proposal.id), proposal.staged, output) { context.ensureActive() }
            return proposal
        }

        override suspend fun approve(proposalId: String): WorkspaceEditProposal? {
            requireAppUid()
            val stored = ledger.proposal(root, proposalId) ?: return null
            return observed(root, stored.snapshot.id, "approve") { approvals.approve(root, stored) }
        }

        override fun reject(proposalId: String): WorkspaceEditProposal? = finish(proposalId, WorkspaceProposalState.REJECTED)
        override fun cancel(proposalId: String): WorkspaceEditProposal? = finish(proposalId, WorkspaceProposalState.CANCELLED)

        private fun finish(proposalId: String, state: WorkspaceProposalState): WorkspaceEditProposal? {
            requireAppUid()
            val proposal = get(proposalId) ?: return null
            return observed(root, proposal.id, "decide") { ledger.finish(root, proposal.id, state) }
        }
    }

    private inline fun <T : WorkspaceEditProposal?> observed(root: WorkspaceRootKey, id: String, stage: String, block: () -> T): T {
        val started = System.nanoTime()
        val result = try {
            block()
        } catch (failure: Exception) {
            emit(root, id, stage, if (failure is CancellationException) "cancelled" else "failed", started)
            throw failure
        }
        emit(root, id, stage, result?.state?.name ?: "unavailable", started)
        return result
    }

    private fun emit(root: WorkspaceRootKey, id: String, stage: String, outcome: String, started: Long) {
        runCatching {
            val fields = JsonValue.Object.Builder()
                .put("owner", Digests.sha256HexUtf8(root.owner).take(16))
                .put("stage", stage).put("outcome", outcome)
                .put("elapsedMs", ((System.nanoTime() - started) / 1_000_000).coerceAtLeast(0)).build()
            logger.log(LogRecord(LogLevel.INFO, "workspace.proposal", correlationId = CorrelationId.parse(id), fields = fields))
        }
    }

    private fun requireAppUid() {
        if (!Process.isApplicationUid(appUid) || Process.myUid() != appUid || Binder.getCallingUid() != appUid) {
            throw SecurityException("workspace requires the app identity")
        }
    }
}
