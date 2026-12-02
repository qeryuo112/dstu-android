package com.deepstudent.features.chat.data.subagent

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.subagent.SubagentDenial
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.data.integer
import com.deepstudent.features.chat.data.text
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.services.runtime.api.RuntimeRecordKey
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import java.time.Instant

data class SubagentWorkspaceBinding(val workspaceId: String, val sessionId: String, val depth: Int)

internal fun SqlReadOperations.readWorkspaceBinding(sessionId: String): SubagentWorkspaceBinding? =
    activeWorkspaceSession(sessionId).binding()

internal fun SqlOperations.bindWorkspace(sessionId: String, at: Instant): SubagentWorkspaceBinding {
    val session = activeWorkspaceSession(sessionId)
    session.binding()?.let { return it }
    val workspaceId = "ws_android_" + Digests.sha256HexUtf8("s322.workspace\u0000$sessionId")
    val timestamp = at.toString()
    execute(
        """INSERT OR IGNORE INTO workspace_index(workspace_id,creator_session_id,created_at,updated_at) VALUES (?,?,?,?)""",
        listOf(workspaceId, sessionId, timestamp, timestamp).map(::text),
    )
    requireWorkspaceOwner(workspaceId, sessionId)
    execute(
        """UPDATE chat_v2_sessions SET workspace_id=?,updated_at=?
           WHERE id=? AND persist_status='active' AND deleted_at IS NULL AND workspace_id IS NULL""",
        listOf(workspaceId, timestamp, sessionId).map(::text),
    )
    if (query("SELECT changes()") { it.long(0) }.single() != 1L) denyWorkspaceParent()
    return SubagentWorkspaceBinding(workspaceId, sessionId, session.depth)
}

internal fun SqlReadOperations.activeSubagentOwners(task: RuntimeTaskGeneration): List<SubagentOwner> = query(
    """SELECT p.workspace_id,p.parent_session FROM __android_subagent_parents p
       WHERE p.parent_task=? AND p.generation=? AND EXISTS (
           SELECT 1 FROM __android_subagent_runs r WHERE r.parent_task=p.parent_task AND r.generation=p.generation
           AND r.state IN ('pending','running'))""",
    listOf(text(task.taskId.value), integer(task.generation)),
) { SubagentOwner(it.text(0), it.text(1), task) }

private fun SqlReadOperations.activeWorkspaceSession(sessionId: String): WorkspaceSession {
    requireWorkspaceKey(sessionId)
    val session = query(
        """SELECT workspace_id,metadata_json FROM chat_v2_sessions
           WHERE id=? AND persist_status='active' AND deleted_at IS NULL""",
        listOf(text(sessionId)),
    ) { row ->
        val workspaceId = if (row.isNull(0)) null else row.text(0).also(::requireWorkspaceKey)
        val metadata = if (row.isNull(1)) null else row.text(1)
        WorkspaceSession(sessionId, workspaceId, readDepth(sessionId, metadata))
    }.singleOrNull() ?: denyWorkspaceParent()
    session.workspaceId?.let { requireWorkspaceOwner(it, sessionId) }
    return session
}

private fun SqlReadOperations.requireWorkspaceOwner(workspaceId: String, sessionId: String) {
    val owned = query(
        "SELECT 1 FROM workspace_index WHERE workspace_id=? AND creator_session_id=? AND status='active' AND deleted_at IS NULL",
        listOf(text(workspaceId), text(sessionId)),
    ) { true }.singleOrNull()
    if (owned != true) denyWorkspaceParent()
}

private fun requireWorkspaceKey(value: String) {
    try {
        RuntimeRecordKey.parse(value)
    } catch (_: IllegalArgumentException) {
        denyWorkspaceParent()
    }
}

private fun readDepth(sessionId: String, raw: String?): Int {
    val metadata = try {
        raw?.let { JsonValue.parseObject(it) }
    } catch (_: DstuException) {
        denyWorkspaceParent()
    }
    val depth = metadata?.get("subagent_depth")
    if (depth == null && sessionId.startsWith("sess_") && metadata?.get("is_subagent") != JsonValue.Bool(true)) return 0
    return (depth as? JsonValue.Number)?.asLongOrNull()
        ?.takeIf { it in 0L..SubagentLimits.MAX_DEPTH.toLong() }?.toInt() ?: denyWorkspaceParent()
}

private data class WorkspaceSession(val sessionId: String, val workspaceId: String?, val depth: Int) {
    fun binding(): SubagentWorkspaceBinding? = workspaceId?.let { SubagentWorkspaceBinding(it, sessionId, depth) }
}

private fun denyWorkspaceParent(): Nothing = throw SubagentRejected(SubagentDenial.PARENT)
