package com.deepstudent.app.storage.agentworkspace

import com.deepstudent.features.workspace.data.agent.WorkspaceProposalBytes
import com.deepstudent.platform.database.SqlDatabase

internal const val ROOTS = "__android_agent_workspace_roots"
internal const val BINDINGS = "__android_agent_workspace_bindings"
internal const val PROPOSALS = "__android_agent_workspace_proposals"

internal fun SqlDatabase.initializeAgentWorkspaceSchema() = transaction {
    execute(
        """CREATE TABLE IF NOT EXISTS $ROOTS(
            owner TEXT NOT NULL, root_id TEXT NOT NULL,
            PRIMARY KEY(owner,root_id))
        """.trimIndent(),
    )
    execute(
        """CREATE TABLE IF NOT EXISTS $BINDINGS(
            owner TEXT NOT NULL, root_id TEXT NOT NULL, relative_path TEXT NOT NULL, file_id TEXT NOT NULL UNIQUE,
            PRIMARY KEY(owner,root_id,relative_path), FOREIGN KEY(owner,root_id) REFERENCES $ROOTS(owner,root_id))
        """.trimIndent(),
    )
    execute(
        """CREATE TABLE IF NOT EXISTS $PROPOSALS(
            owner TEXT NOT NULL, root_id TEXT NOT NULL, proposal_id TEXT NOT NULL, relative_path TEXT NOT NULL,
            file_id TEXT NOT NULL, media_type TEXT NOT NULL, expected_sha TEXT, expected_time TEXT, expected_name TEXT,
            staged_size INTEGER NOT NULL CHECK(staged_size BETWEEN 0 AND ${WorkspaceProposalBytes.MAX_BYTES}), staged_sha TEXT NOT NULL,
            state TEXT NOT NULL CHECK(state IN ('PENDING','APPLIED','CONFLICT','REJECTED','CANCELLED')),
            committed_sha TEXT, committed_time TEXT, committed_name TEXT,
            CHECK((expected_sha IS NULL) = (expected_time IS NULL) AND (expected_sha IS NULL) = (expected_name IS NULL)),
            CHECK((state='APPLIED') = (committed_sha IS NOT NULL AND committed_time IS NOT NULL AND committed_name IS NOT NULL)),
            PRIMARY KEY(owner,root_id,proposal_id), FOREIGN KEY(owner,root_id) REFERENCES $ROOTS(owner,root_id))
        """.trimIndent(),
    )
}
