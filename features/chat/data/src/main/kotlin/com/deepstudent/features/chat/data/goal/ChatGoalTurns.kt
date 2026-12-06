package com.deepstudent.features.chat.data.goal

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.goal.ChatGoalRules
import com.deepstudent.features.chat.data.readGeneration
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import java.time.Duration
import java.time.Instant

internal fun SqlDatabase.ensureGoalRuntimeSchema() = transaction {
    execute(
        """CREATE TABLE IF NOT EXISTS __android_chat_goal_turns(
        task_id TEXT NOT NULL,generation INTEGER NOT NULL,session_id TEXT NOT NULL,goal_id TEXT NOT NULL,
        revision INTEGER NOT NULL,variant_id TEXT NOT NULL,started_at_ms INTEGER NOT NULL,
        wake INTEGER NOT NULL,terminal INTEGER NOT NULL DEFAULT 0,stop_status TEXT,PRIMARY KEY(task_id,generation))
        """.trimIndent(),
    )
}

internal fun SqlOperations.claimGoalTurn(plan: ChatGenerationPlan) {
    val turn = plan.goal ?: return
    val captured = turn.goal ?: return
    val session = plan.request.sessionId
    if (captured.sessionId != session) goalConflict()
    var current = requireGoal(session, captured.goalId, captured.revision)
    if (!turn.wake && current.status == ChatGoalStatus.WAITING_USER) {
        current = updateGoalStatus(current, ChatGoalStatus.ACTIVE, plan.attempt.startedAt)
    }
    if (current.status != ChatGoalStatus.ACTIVE) goalConflict()
    if (turn.wake) current = claimGoalWake(current, plan.attempt.startedAt)
    execute(
        """INSERT INTO __android_chat_goal_turns(task_id,generation,session_id,goal_id,revision,variant_id,started_at_ms,wake)
        VALUES(?,?,?,?,?,?,?,?)
        """.trimIndent(),
        listOf(
            goalText(plan.attempt.taskId.value),
            goalInteger(plan.attempt.generation),
            goalText(session),
            goalText(current.goalId),
            goalInteger(current.revision),
            goalText(plan.slots.first().id),
            goalInteger(plan.attempt.startedAt.toEpochMilli()),
            goalInteger(if (turn.wake) 1L else 0L),
        ),
    )
}

internal fun SqlOperations.finishGoalTurn(taskId: TaskId, generation: Long, state: String, at: Instant) {
    val identity = listOf(goalText(taskId.value), goalInteger(generation))
    val binding = query(
        """SELECT session_id,goal_id,revision,started_at_ms,stop_status FROM __android_chat_goal_turns
        WHERE task_id=? AND generation=? AND terminal=0
        """.trimIndent(),
        identity,
    ) { GoalTerminalBinding(it.text(0), it.text(1), it.long(2), it.long(3), if (it.isNull(4)) null else it.text(4)) }.singleOrNull()
        ?: return
    val current = readGoal(binding.sessionId)?.takeIf { it.goalId == binding.goalId }
    if (current != null) {
        val tokens = query(
            "SELECT total_tokens FROM __android_chat_variant_usage WHERE task_id=? AND generation=? AND total_tokens IS NOT NULL",
            identity,
        ) { it.long(0) }.fold(0L, ::addGoalCount)
        val elapsed = Duration.between(Instant.ofEpochMilli(binding.startedAtMillis), at).seconds.coerceAtLeast(0L)
        val accounting = current.accounting
        val status = binding.statusFor(current, state)
        execute(
            """UPDATE chat_v2_goals SET tokens_used=?,time_used_seconds=?,status=?,updated_at_ms=?
            WHERE session_id=? AND goal_id=? AND updated_at_ms=?
            """.trimIndent(),
            listOf(
                goalInteger(addGoalCount(accounting.tokensUsed, tokens)),
                goalInteger(addGoalCount(accounting.timeUsedSeconds, elapsed)),
                goalText(status),
                goalInteger(nextGoalRevision(current.revision, at)),
            ) + current.goalIdentity(),
        )
    }
    execute("UPDATE __android_chat_goal_turns SET terminal=1 WHERE task_id=? AND generation=? AND terminal=0", identity)
}

private class GoalTerminalBinding(
    val sessionId: String,
    val goalId: String,
    val revision: Long,
    val startedAtMillis: Long,
    val stopStatus: String?,
) {
    fun statusFor(current: ChatGoal, state: String): String {
        if (revision != current.revision || current.status != ChatGoalStatus.ACTIVE) return current.status.wire
        return when {
            stopStatus != null -> stopStatus
            state == "cancelled" -> ChatGoalStatus.PAUSED.wire
            state != "success" -> ChatGoalStatus.BLOCKED.wire
            else -> current.status.wire
        }
    }
}

private fun SqlOperations.claimGoalWake(current: ChatGoal, at: Instant): ChatGoal {
    if (ChatGoalRules.exhausted(current)) goalConflict()
    execute(
        """UPDATE chat_v2_goals SET continuation_count=?,updated_at_ms=?
        WHERE session_id=? AND goal_id=? AND updated_at_ms=?
        """.trimIndent(),
        listOf(
            goalInteger(addGoalCount(current.accounting.continuationCount, 1L)),
            goalInteger(nextGoalRevision(current.revision, at)),
        ) + current.goalIdentity(),
    )
    return checkNotNull(readGoal(current.sessionId))
}

internal fun addGoalCount(left: Long, right: Long): Long {
    require(left >= 0L && right >= 0L) { "negative goal accounting" }
    return if (left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
}

internal fun SqlOperations.rejectUnclaimedGoal(rejection: com.deepstudent.features.chat.backend.goal.ChatGoalRejection) {
    val captured = rejection.turn.goal ?: return
    if (captured.sessionId != rejection.sessionId) return
    if (readGeneration(rejection.task.taskId, rejection.task.generation) != null) return
    val current = readGoal(rejection.sessionId)?.takeIf {
        it.goalId == captured.goalId && it.revision == captured.revision && it.status == ChatGoalStatus.ACTIVE
    } ?: return
    updateGoalStatus(current, rejection.status, rejection.at)
}
