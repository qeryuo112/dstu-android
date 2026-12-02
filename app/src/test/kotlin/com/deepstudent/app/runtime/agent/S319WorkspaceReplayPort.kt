package com.deepstudent.app.runtime.agent

import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.workspace.api.agent.AgentWorkspace
import com.deepstudent.features.workspace.api.agent.WorkspaceEditProposal
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalState
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalSubmission
import com.deepstudent.features.workspace.api.agent.WorkspaceRootKey
import com.deepstudent.features.workspace.api.agent.WorkspaceStagedContent
import java.util.concurrent.atomic.AtomicReference

/** Host-side substitute only for the VFS/Android identity boundary. */
internal class S319WorkspaceReplayPort(private val selected: WorkspaceRootKey) : AgentWorkspace {
    val draft = AtomicReference<Pair<String, String>?>(null)

    @Volatile var rules = "项目 & <规则>"

    override fun containsRoot(root: WorkspaceRootKey): Boolean = root == selected

    override suspend fun readProjectRules(root: WorkspaceRootKey): String {
        check(root == selected)
        return rules
    }

    override fun submissions(root: WorkspaceRootKey): WorkspaceProposalSubmission {
        check(root == selected)
        return WorkspaceProposalSubmission { path, stream ->
            val bytes = stream.readBytes()
            check(draft.compareAndSet(null, path to bytes.decodeToString()))
            WorkspaceEditProposal(
                PROPOSAL,
                path,
                "fixture-file",
                null,
                WorkspaceStagedContent(bytes.size.toLong(), Digests.sha256Hex(bytes)),
                WorkspaceProposalState.PENDING,
                null,
            )
        }
    }

    override fun createRoot(root: WorkspaceRootKey): Nothing = error("generation must not select a workspace")

    override fun bindExisting(root: WorkspaceRootKey, relativePath: String, fileId: String): Nothing =
        error("generation must not bind files")

    override fun review(root: WorkspaceRootKey): Nothing = error("generation must not review drafts")

    companion object {
        const val PROPOSAL = "619aabf8-079f-4a19-9a99-43a1933d3648"
    }
}
