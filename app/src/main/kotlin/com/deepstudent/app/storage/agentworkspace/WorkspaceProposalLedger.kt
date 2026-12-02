package com.deepstudent.app.storage.agentworkspace

import com.deepstudent.features.workspace.api.agent.WorkspaceEditProposal
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalState
import com.deepstudent.features.workspace.api.agent.WorkspaceRootKey
import com.deepstudent.features.workspace.api.agent.WorkspaceStagedContent
import com.deepstudent.features.workspace.backend.agent.WorkspaceProposalTarget
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.resources.api.WorkspaceFileVersion

internal class WorkspaceProposalLedger(private val database: SqlDatabase) {
    init {
        database.initializeAgentWorkspaceSchema()
    }

    fun createRoot(root: WorkspaceRootKey) = database.transaction {
        execute("INSERT INTO $ROOTS(owner,root_id) VALUES(?,?) ON CONFLICT(owner,root_id) DO NOTHING", root.params())
    }

    fun bindExisting(root: WorkspaceRootKey, path: String, fileId: String, isActive: () -> Boolean) = database.transaction {
        requireRoot(root)
        require(isActive()) { "not an active workspace file" }
        val existing = boundFile(root, path)
        if (existing == fileId) return@transaction
        require(existing == null && !isAlreadyBound(fileId)) { "workspace binding already exists" }
        insertBinding(root, path, fileId)
    }

    fun boundFile(root: WorkspaceRootKey, path: String): String? = database.boundFile(root, path)

    fun capture(root: WorkspaceRootKey, path: String, capture: (String?) -> WorkspaceProposalTarget): WorkspaceProposalTarget =
        database.readSnapshot {
            requireRoot(root)
            capture(boundFile(root, path))
        }

    fun proposal(root: WorkspaceRootKey, id: String): StoredWorkspaceProposal? = database.proposal(root, id)

    fun add(root: WorkspaceRootKey, stored: StoredWorkspaceProposal, checkCancellation: () -> Unit) = database.transaction {
        requireRoot(root)
        val proposal = stored.snapshot
        checkCancellation()
        execute(
            """INSERT INTO $PROPOSALS(owner,root_id,proposal_id,relative_path,file_id,media_type,
                expected_sha,expected_time,expected_name,staged_size,staged_sha,state) VALUES(?,?,?,?,?,?,?,?,?,?,?,'PENDING')
            """.trimIndent(),
            root.params() + listOf(text(proposal.id), text(proposal.relativePath), text(proposal.fileId), text(stored.mediaType)) +
                proposal.expected.params() + listOf(SqlValue.Integer(proposal.staged.size), text(proposal.staged.sha256)),
        )
        checkCancellation()
    }

    fun finish(root: WorkspaceRootKey, id: String, state: WorkspaceProposalState): WorkspaceEditProposal? = database.transaction {
        val current = proposal(root, id)?.snapshot ?: return@transaction null
        if (current.state != WorkspaceProposalState.PENDING) return@transaction current
        execute("UPDATE $PROPOSALS SET state=? WHERE $PROPOSAL_KEY", listOf(text(state.name)) + root.params(id))
        current.copy(state = state)
    }
}

internal data class StoredWorkspaceProposal(val snapshot: WorkspaceEditProposal, val mediaType: String)

/** Both operations below are called only inside the VFS owner's own publishing transaction. */
internal fun SqlOperations.requirePublishable(root: WorkspaceRootKey, stored: StoredWorkspaceProposal) {
    val proposal = stored.snapshot
    val current = this.proposal(root, proposal.id) ?: throw WorkspaceDecisionChanged(null)
    if (current.snapshot.state != WorkspaceProposalState.PENDING) throw WorkspaceDecisionChanged(current.snapshot)
    check(current == stored) { "staged workspace proposal identity changed" }
    val expectedBinding = if (proposal.expected == null) null else proposal.fileId
    if (boundFile(root, proposal.relativePath) != expectedBinding) throw WorkspaceBindingChanged()
}

internal fun SqlOperations.recordApplied(root: WorkspaceRootKey, proposal: WorkspaceEditProposal, version: WorkspaceFileVersion) {
    if (proposal.expected == null) insertBinding(root, proposal.relativePath, proposal.fileId)
    execute(
        "UPDATE $PROPOSALS SET state='APPLIED', committed_sha=?, committed_time=?, committed_name=? WHERE $PROPOSAL_KEY",
        version.params() + root.params(proposal.id),
    )
}

internal class WorkspaceDecisionChanged(val current: WorkspaceEditProposal?) : RuntimeException("workspace decision already made")
internal class WorkspaceBindingChanged : RuntimeException("workspace binding changed")

/** Read selection without initializing the lazy proposal ledger for ordinary chats. */
internal fun SqlDatabase.containsWorkspaceRoot(root: WorkspaceRootKey): Boolean = readSnapshot {
    val initialized = query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", listOf(text(ROOTS))) { true }.isNotEmpty()
    initialized && containsRoot(root)
}

private fun SqlReadOperations.requireRoot(root: WorkspaceRootKey) {
    require(containsRoot(root)) { "workspace root unavailable" }
}

private fun SqlReadOperations.containsRoot(root: WorkspaceRootKey): Boolean =
    query("SELECT 1 FROM $ROOTS WHERE $ROOT_KEY", root.params()) { true }.isNotEmpty()

private fun SqlReadOperations.boundFile(root: WorkspaceRootKey, path: String): String? =
    query("SELECT file_id FROM $BINDINGS WHERE $ROOT_KEY AND relative_path=?", root.params(path)) { it.text(0) }.singleOrNull()

private fun SqlReadOperations.isAlreadyBound(fileId: String): Boolean =
    query("SELECT 1 FROM $BINDINGS WHERE file_id=?", listOf(text(fileId))) { it.long(0) }.isNotEmpty()

private fun SqlOperations.insertBinding(root: WorkspaceRootKey, path: String, fileId: String) = execute(
    "INSERT INTO $BINDINGS(owner,root_id,relative_path,file_id) VALUES(?,?,?,?)",
    root.params(path, fileId),
)

private fun SqlReadOperations.proposal(root: WorkspaceRootKey, id: String): StoredWorkspaceProposal? = query(
    """SELECT relative_path,file_id,media_type,expected_sha,expected_time,expected_name,staged_size,staged_sha,
        state,committed_sha,committed_time,committed_name FROM $PROPOSALS WHERE $PROPOSAL_KEY
    """.trimIndent(),
    root.params(id),
) { row ->
    StoredWorkspaceProposal(
        WorkspaceEditProposal(
            id,
            row.text(0),
            row.text(1),
            row.version(3),
            WorkspaceStagedContent(row.long(6), row.text(7)),
            WorkspaceProposalState.valueOf(row.text(8)),
            row.version(9),
        ),
        row.text(2),
    )
}.singleOrNull()

private fun WorkspaceRootKey.params(vararg rest: String) = listOf(text(owner), text(rootId)) + rest.map(::text)
private fun WorkspaceFileVersion?.params() = listOf(this?.sha256, this?.updatedAt, this?.displayName).map {
    it?.let(::text) ?: SqlValue.Null
}
private fun SqlRow.version(index: Int): WorkspaceFileVersion? =
    if (isNull(index)) null else WorkspaceFileVersion(text(index), text(index + 1), text(index + 2))

private fun text(value: String) = SqlValue.Text(value)
private const val ROOT_KEY = "owner=? AND root_id=?"
private const val PROPOSAL_KEY = "$ROOT_KEY AND proposal_id=?"
