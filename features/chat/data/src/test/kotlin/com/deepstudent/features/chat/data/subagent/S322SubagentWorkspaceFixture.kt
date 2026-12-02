package com.deepstudent.features.chat.data.subagent

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentQuota
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentTask
import com.deepstudent.features.chat.data.text
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeEvent
import com.deepstudent.services.runtime.api.RuntimeExecution
import com.deepstudent.services.runtime.api.RuntimeOwnership
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskQuery
import com.deepstudent.services.runtime.api.TaskCursor
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission
import com.deepstudent.services.runtime.api.TaskTimes
import java.io.File
import java.nio.file.Files
import java.time.Instant

internal class S322SubagentWorkspaceFixture : AutoCloseable {
    private val directory = Files.createTempDirectory("s322-workspace-").toFile()
    private val repository = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { it.resolve("config/schema/final-lock.json").isFile }

    fun open(): SqlDatabase = DatabaseFactory.openShared(
        directory.resolve("chat_v2.db"),
        SharedDatabase.CHAT_V2,
        MigrationSource { repository.resolve(it).readBytes() },
    )

    override fun close() {
        directory.deleteRecursively()
    }
}

internal fun SqlDatabase.s322Session(
    id: String,
    workspace: String? = null,
    metadata: String? = null,
    status: String = "active",
    deletedAt: Instant? = null,
    mode: String = "chat",
) = execute(
    """INSERT INTO chat_v2_sessions(id,mode,persist_status,created_at,updated_at,metadata_json,workspace_id,deleted_at)
       VALUES (?,?,?,?,?,?,?,?)""",
    listOf(
        id,
        mode,
        status,
        S322_STORAGE_T0.toString(),
        S322_STORAGE_T0.toString(),
        metadata,
        workspace,
        deletedAt?.toString(),
    ).map(::text),
)

internal fun SqlDatabase.s322Workspace(id: String, creator: String, status: String = "active", deletedAt: Instant? = null) = execute(
    """INSERT INTO workspace_index(workspace_id,creator_session_id,status,created_at,updated_at,deleted_at) VALUES (?,?,?,?,?,?)""",
    listOf(id, creator, status, S322_STORAGE_T0.toString(), S322_STORAGE_T0.toString(), deletedAt?.toString()).map(::text),
)

internal fun SqlDatabase.s322Snapshot() = S322WorkspaceSnapshot(
    query(
        """SELECT json_array(id,mode,title,persist_status,created_at,updated_at,metadata_json,description,summary_hash,
           workspace_id,group_id,title_locked,device_id,local_version,deleted_at,tags_hash,last_compaction_id)
           FROM chat_v2_sessions ORDER BY id""",
    ) { it.text(0) },
    query(
        """SELECT json_array(workspace_id,name,status,creator_session_id,created_at,updated_at,device_id,local_version,deleted_at)
           FROM workspace_index ORDER BY workspace_id""",
    ) { it.text(0) },
    query("SELECT table_name,record_id,operation FROM __change_log ORDER BY id") { Triple(it.text(0), it.text(1), it.text(2)) },
)

internal data class S322WorkspaceSnapshot(
    val sessions: List<String>,
    val workspaces: List<String>,
    val changes: List<Triple<String, String, String>>,
)

internal fun SqlDatabase.s322RunCounts() = query(
    """SELECT (SELECT count(*) FROM subagent_task),(SELECT count(*) FROM __android_subagent_parents),
              (SELECT count(*) FROM __android_subagent_runs),(SELECT count(*) FROM completion_outbox)""",
) { listOf(it.long(0), it.long(1), it.long(2), it.long(3)) }.single()

internal fun SqlDatabase.s322SharedOnlyRun(id: String, workspace: String) = execute(
    """INSERT INTO subagent_task(id,workspace_id,agent_session_id,status,needs_recovery,task_content,initial_task,last_active_at,created_at)
       VALUES (?,?,?,'running',1,'synthetic shared-only row','synthetic shared-only row',?,?)""",
    listOf(id, workspace, "subagent_s322_sync_only", S322_STORAGE_T0.toString(), S322_STORAGE_T0.toString()).map(::text),
)

internal fun SqlDatabase.s322RunRows() = query(
    """SELECT id,json_array(workspace_id,agent_session_id,skill_id,status,task_content,initial_task,needs_recovery,
           started_at,last_active_at,completed_at,created_at,result_summary) FROM subagent_task ORDER BY id""",
) { it.text(0) to it.text(1) }.toMap()

internal fun s322ExpectedWorkspaceId(sessionId: String) = "ws_android_" + Digests.sha256HexUtf8("s322.workspace\u0000$sessionId")

internal fun s322Parent(owner: SubagentOwner, depth: Int = 0) =
    SubagentParent(owner, depth, ChatRunBudget(owner.sessionId), S322_STORAGE_T0.plusSeconds(90))

internal fun s322RecoveryRequest(key: String) =
    SubagentRequest(key, SubagentTask.ANSWER_A, "synthetic fixture", SubagentQuota(1uL, 0, 1_000))

internal val S322_STORAGE_T0 = Instant.parse("2026-01-01T00:00:00Z")

internal class S322WorkspaceFence(private val owner: SubagentOwner) : RuntimeTaskQuery {
    private val kind = TaskKind.parse("fixture.s322.workspace")
    val context = object : RuntimeTaskContext {
        override val taskId = owner.task.taskId
        override val generation = owner.task.generation
        override suspend fun checkpoint(value: JsonValue?) = error("no work is expected")
        override suspend fun transition(state: RuntimeState) = error("no work is expected")
        override suspend fun renewLease() = error("no work is expected")
    }

    override suspend fun snapshot(taskId: TaskId): RuntimeSnapshot? = if (taskId != owner.task.taskId) {
        null
    } else {
        RuntimeSnapshot(
            taskId,
            kind,
            RuntimeState.RUNNING,
            TaskSubmission(kind),
            RuntimeOwnership(owner.task.generation, 1, "workspace-fixture", S322_STORAGE_T0.plusSeconds(120)),
            RuntimeExecution(null, false, null, null, null),
            TaskTimes(S322_STORAGE_T0, S322_STORAGE_T0),
            TaskCursor.ZERO,
        )
    }

    override suspend fun events(taskId: TaskId, after: TaskCursor): List<RuntimeEvent> = emptyList()
}
