package com.deepstudent.features.chat.data.goal

import com.deepstudent.features.chat.api.chatConflict
import com.deepstudent.features.chat.api.chatInvalidOperation
import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalAccounting
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.goal.ChatGoalRules
import com.deepstudent.features.chat.data.hasLiveChatGeneration
import com.deepstudent.features.chat.data.readChat
import com.deepstudent.features.chat.data.readGeneration
import com.deepstudent.features.chat.data.requireIdleChatGeneration
import com.deepstudent.features.chat.data.requireWritable
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

class SqlChatGoalStore(private val database: () -> SqlDatabase) {
    private val changes = MutableStateFlow(0L)

    suspend fun get(sessionId: String): ChatGoal? = withContext(Dispatchers.IO) { database().readSnapshot { readGoal(sessionId) } }

    fun observe(sessionId: String) = changes.map { get(sessionId) }.distinctUntilChanged()

    suspend fun create(sessionId: String, objective: String, tokenBudget: Long?, at: Instant): ChatGoal {
        val clean = ChatGoalRules.objective(objective)
        ChatGoalRules.budget(tokenBudget)
        return write {
            requireIdleChatGeneration(sessionId)
            insertGoal(sessionId, clean, tokenBudget, at)
        }
    }

    suspend fun edit(sessionId: String, goalId: String, revision: Long, objective: String, tokenBudget: Long?, at: Instant): ChatGoal {
        val clean = ChatGoalRules.objective(objective)
        ChatGoalRules.budget(tokenBudget)
        return write {
            requireGoalWritableSession(sessionId)
            val before = requireGoal(sessionId, goalId, revision)
            execute(
                "UPDATE chat_v2_goals SET objective=?,token_budget=?,updated_at_ms=? WHERE session_id=? AND goal_id=? AND updated_at_ms=?",
                listOf(goalText(clean), goalInteger(tokenBudget), goalInteger(nextGoalRevision(before.revision, at))) +
                    before.goalIdentity(),
            )
            checkNotNull(readGoal(sessionId))
        }
    }

    suspend fun pause(sessionId: String, goalId: String, revision: Long, at: Instant): ChatGoal =
        transition(sessionId, goalId, revision, at, ChatGoalRules.pausable, ChatGoalStatus.PAUSED)

    suspend fun resume(sessionId: String, goalId: String, revision: Long, at: Instant, owned: RuntimeTaskGeneration? = null): ChatGoal =
        write {
            requireGoalWritableSession(sessionId)
            requireGoalResumeSlot(sessionId, owned)
            val before = requireGoal(sessionId, goalId, revision)
            if (before.status !in ChatGoalRules.resumable) goalConflict()
            updateGoalStatus(before, ChatGoalStatus.ACTIVE, at)
        }

    suspend fun clear(sessionId: String, goalId: String, revision: Long) = write {
        if (readGoal(sessionId) != null) {
            requireGoalWritableSession(sessionId)
            val before = requireGoal(sessionId, goalId, revision)
            execute(
                "DELETE FROM chat_v2_goals WHERE session_id=? AND goal_id=? AND updated_at_ms=?",
                before.goalIdentity(),
            )
        }
    }

    suspend fun stop(goal: ChatGoal, status: ChatGoalStatus, at: Instant): ChatGoal {
        require(status == ChatGoalStatus.BUDGET_LIMITED || status == ChatGoalStatus.USAGE_LIMITED || status == ChatGoalStatus.BLOCKED)
        return transition(goal.sessionId, goal.goalId, goal.revision, at, setOf(ChatGoalStatus.ACTIVE), status)
    }

    suspend fun boundGoalId(taskId: com.deepstudent.core.common.id.TaskId, generation: Long): String? = withContext(Dispatchers.IO) {
        database().query(
            "SELECT goal_id FROM __android_chat_goal_turns WHERE task_id=? AND generation=?",
            listOf(goalText(taskId.value), goalInteger(generation)),
        ) { it.text(0) }.singleOrNull()
    }

    fun refresh() {
        changes.update { addGoalCount(it, 1L) }
    }

    private suspend fun transition(
        sessionId: String,
        goalId: String,
        revision: Long,
        at: Instant,
        allowed: Set<ChatGoalStatus>,
        status: ChatGoalStatus,
    ): ChatGoal = write {
        requireGoalWritableSession(sessionId)
        val before = requireGoal(sessionId, goalId, revision)
        if (before.status !in allowed) goalConflict()
        updateGoalStatus(before, status, at)
    }

    private suspend fun <T> write(body: SqlOperations.() -> T): T = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        database().transaction {
            active.ensureActive()
            body().also { active.ensureActive() }
        }.also { refresh() }
    }
}

internal fun SqlReadOperations.readGoal(sessionId: String): ChatGoal? = query(
    """SELECT session_id,goal_id,objective,status,token_budget,tokens_used,time_used_seconds,continuation_count,
    created_at_ms,updated_at_ms FROM chat_v2_goals WHERE session_id=?
    """.trimIndent(),
    listOf(goalText(sessionId)),
    ::goalRow,
).singleOrNull()

internal fun SqlReadOperations.requireGoal(sessionId: String, goalId: String, revision: Long): ChatGoal {
    val goal = readGoal(sessionId) ?: goalConflict()
    if (goal.goalId != goalId || goal.revision != revision) goalConflict()
    return goal
}

internal fun SqlOperations.updateGoalStatus(before: ChatGoal, status: ChatGoalStatus, at: Instant): ChatGoal {
    execute(
        "UPDATE chat_v2_goals SET status=?,updated_at_ms=? WHERE session_id=? AND goal_id=? AND updated_at_ms=?",
        listOf(goalText(status.wire), goalInteger(nextGoalRevision(before.revision, at))) + before.goalIdentity(),
    )
    return checkNotNull(readGoal(before.sessionId))
}

internal fun ChatGoal.goalIdentity() = listOf(goalText(sessionId), goalText(goalId), goalInteger(revision))
internal fun nextGoalRevision(before: Long?, at: Instant): Long =
    if (before == null) at.toEpochMilli() else maxOf(Math.addExact(before, 1L), at.toEpochMilli())

internal fun goalConflict(): Nothing = chatConflict(
    "CHAT_GOAL_CONFLICT",
    "goal is missing, changed, or does not allow this operation",
)

internal fun goalText(value: String): SqlValue = SqlValue.Text(value)
internal fun goalInteger(value: Long?): SqlValue = value?.let(SqlValue::Integer) ?: SqlValue.Null

private fun goalRow(row: SqlRow) = ChatGoal(
    row.text(0),
    row.text(1),
    row.text(2),
    ChatGoalStatus.entries.single { it.wire == row.text(3) },
    ChatGoalAccounting(if (row.isNull(4)) null else row.long(4), row.long(5), row.long(6), row.long(7)),
    row.long(8),
    row.long(9),
)

internal fun SqlOperations.insertGoal(sessionId: String, clean: String, tokenBudget: Long?, at: Instant): ChatGoal {
    val existing = readGoal(sessionId)
    if (existing != null && existing.status != ChatGoalStatus.COMPLETE) goalConflict()
    requireGoalWritableSession(sessionId)
    val revision = nextGoalRevision(existing?.revision, at)
    execute(
        """INSERT INTO chat_v2_goals(session_id,goal_id,objective,status,token_budget,tokens_used,
        time_used_seconds,continuation_count,created_at_ms,updated_at_ms) VALUES(?,?,?,'active',?,0,0,0,?,?)
        ON CONFLICT(session_id) DO UPDATE SET goal_id=excluded.goal_id,objective=excluded.objective,status='active',
        token_budget=excluded.token_budget,tokens_used=0,time_used_seconds=0,continuation_count=0,
        created_at_ms=excluded.created_at_ms,updated_at_ms=excluded.updated_at_ms
        """.trimIndent(),
        listOf(
            goalText(sessionId),
            goalText("goal_${UUID.randomUUID()}"),
            goalText(clean),
            goalInteger(tokenBudget),
            goalInteger(at.toEpochMilli()),
            goalInteger(revision),
        ),
    )
    return checkNotNull(readGoal(sessionId))
}

internal fun SqlReadOperations.requireGoalWritableSession(sessionId: String) {
    val session = readChat(sessionId)?.session ?: chatInvalidOperation("CHAT_SESSION_NOT_FOUND", "goal session not found")
    session.requireWritable()
}

private fun SqlReadOperations.requireGoalResumeSlot(sessionId: String, owned: RuntimeTaskGeneration?) {
    if (!hasLiveChatGeneration(sessionId)) return
    val run = owned?.let { readGeneration(it.taskId, it.generation) }
    if (run?.sessionId != sessionId || run?.state != "running") requireIdleChatGeneration(sessionId)
}
