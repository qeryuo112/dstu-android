package com.deepstudent.features.chat.data.subagent

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentRun
import com.deepstudent.features.chat.api.subagent.SubagentStatus
import com.deepstudent.features.chat.data.integer
import com.deepstudent.features.chat.data.text
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import java.time.Instant

/** Local execution slots and receipts are not part of migrations, sync, or the worker envelope. */
internal fun SqlOperations.initializeSubagents() {
    execute(
        """CREATE TABLE IF NOT EXISTS __android_subagent_parents (
           parent_task TEXT NOT NULL, generation INTEGER NOT NULL, workspace_id TEXT NOT NULL, parent_session TEXT NOT NULL,
           binding_json TEXT NOT NULL, correlation_id TEXT, admitted_at TEXT NOT NULL, deadline TEXT NOT NULL,
           reserved_rounds INTEGER NOT NULL, reserved_tokens TEXT NOT NULL, reserved_tools TEXT NOT NULL,
           PRIMARY KEY(parent_task, generation))""",
    )
    execute(
        """CREATE TABLE IF NOT EXISTS __android_subagent_runs (
           run_id TEXT PRIMARY KEY NOT NULL, task_id TEXT NOT NULL UNIQUE, agent_session_id TEXT NOT NULL,
           parent_task TEXT NOT NULL, generation INTEGER NOT NULL, request_key TEXT NOT NULL, request_json TEXT NOT NULL,
           state TEXT NOT NULL CHECK(state IN ('pending','running','completed','failed','cancelled','unknown')),
           UNIQUE(parent_task, generation, request_key),
           FOREIGN KEY(parent_task, generation) REFERENCES __android_subagent_parents(parent_task, generation))""",
    )
    execute("CREATE INDEX IF NOT EXISTS __android_subagent_active ON __android_subagent_runs(state)")
    execute(
        """CREATE TABLE IF NOT EXISTS __android_subagent_receipts (
           run_id TEXT PRIMARY KEY NOT NULL REFERENCES __android_subagent_runs(run_id),
           payload_json TEXT NOT NULL, delivered_at TEXT NOT NULL)""",
    )
}

internal const val SUBAGENT_COLUMNS = "r.run_id,r.task_id,r.agent_session_id,r.request_key,r.state,p.correlation_id"
internal const val SUBAGENT_FROM = """FROM __android_subagent_runs r JOIN __android_subagent_parents p
    ON p.parent_task=r.parent_task AND p.generation=r.generation"""
internal const val SUBAGENT_OWNER = "r.parent_task=? AND r.generation=? AND p.workspace_id=? AND p.parent_session=?"

internal data class OwnedSubagent(val run: SubagentRun, val status: SubagentStatus, val correlationId: String?)

internal fun SqlRow.readSubagent() = OwnedSubagent(
    SubagentRun(text(0), TaskId.parse(text(1)), text(2), text(3)),
    SubagentStatus.entries.first { it.wire == text(4) },
    if (isNull(5)) null else text(5),
)

internal fun SubagentOwner.taskArgs() = listOf(text(task.taskId.value), integer(task.generation))
internal fun SubagentOwner.ownerArgs() = taskArgs() + listOf(text(workspaceId), text(sessionId))

internal fun SqlReadOperations.ownedRun(owner: SubagentOwner, runId: String): OwnedSubagent? = query(
    "SELECT $SUBAGENT_COLUMNS $SUBAGENT_FROM WHERE $SUBAGENT_OWNER AND r.run_id=?",
    owner.ownerArgs() + text(runId),
    SqlRow::readSubagent,
).singleOrNull()

internal fun SqlReadOperations.activeInWorkspace(workspaceId: String): Long = query(
    "SELECT count(*) $SUBAGENT_FROM WHERE p.workspace_id=? AND r.state IN ('pending','running')",
    listOf(text(workspaceId)),
) { it.long(0) }.single()

internal fun SqlReadOperations.runningSubagents(): Long = query(
    "SELECT count(*) FROM __android_subagent_runs WHERE state='running'",
) { it.long(0) }.single()

internal fun SqlReadOperations.activeSubagents(owner: SubagentOwner): List<OwnedSubagent> = query(
    "SELECT $SUBAGENT_COLUMNS $SUBAGENT_FROM WHERE $SUBAGENT_OWNER AND r.state IN ('pending','running')",
    owner.ownerArgs(),
    SqlRow::readSubagent,
)

internal fun SqlReadOperations.ownsWorkspace(owner: SubagentOwner): Boolean = query(
    "SELECT 1 FROM workspace_index WHERE workspace_id=? AND creator_session_id=? AND status='active' AND deleted_at IS NULL",
    listOf(text(owner.workspaceId), text(owner.sessionId)),
) { true }.singleOrNull() == true

internal fun SqlOperations.transitionSubagent(
    owner: SubagentOwner,
    row: OwnedSubagent,
    to: SubagentStatus,
    at: Instant,
    completedAt: Instant? = null,
    summary: String? = null,
) {
    execute(
        """UPDATE subagent_task SET status=?, last_active_at=?, needs_recovery=0, completed_at=?, result_summary=?,
           started_at=CASE WHEN ?='running' THEN ? ELSE started_at END
           WHERE id=? AND workspace_id=? AND agent_session_id=? AND status=?""",
        listOf(
            to.wire, at.toString(), completedAt?.toString(), summary, to.wire, at.toString(), row.run.taskId.value,
            owner.workspaceId, row.run.agentSessionId, row.status.wire,
        ).map(::text),
    )
    requireChanged()
    execute(
        "UPDATE __android_subagent_runs SET state=? WHERE run_id=? AND state=?",
        listOf(to.wire, row.run.runId, row.status.wire).map(::text),
    )
    requireChanged()
}

internal fun SqlReadOperations.requireChanged() {
    check(query("SELECT changes()") { it.long(0) }.single() == 1L) { "subagent transition lost its predecessor" }
}
