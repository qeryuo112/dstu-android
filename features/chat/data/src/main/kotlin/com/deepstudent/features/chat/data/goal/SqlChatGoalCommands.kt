package com.deepstudent.features.chat.data.goal

import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.goal.ChatGoalRules
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant

class SqlChatGoalCommands(private val database: () -> SqlDatabase) {
    suspend fun get(plan: ChatGenerationPlan, variantId: String): ChatGoal? = withContext(Dispatchers.IO) {
        database().readSnapshot {
            requirePrimary(plan, variantId)
            val binding = readBinding(plan, variantId)
            binding?.let { expected ->
                readGoal(plan.request.sessionId)?.takeIf { it.goalId == expected.first && it.revision == expected.second }
            }
        }
    }

    suspend fun create(plan: ChatGenerationPlan, variantId: String, objective: String, tokenBudget: Long?, at: Instant): ChatGoal {
        val authorization = plan.goal?.creation ?: goalConflict()
        if (tokenBudget != null && tokenBudget != authorization.allowedTokenBudget) goalConflict()
        val clean = ChatGoalRules.objective(objective)
        return write {
            requirePrimary(plan, variantId)
            if (plan.goal?.goal != null) goalConflict()
            val goal = insertGoal(plan.request.sessionId, clean, authorization.allowedTokenBudget, at)
            execute(
                """INSERT INTO __android_chat_goal_turns(task_id,generation,session_id,goal_id,revision,variant_id,started_at_ms,wake)
                VALUES(?,?,?,?,?,?,?,0)
                """.trimIndent(),
                taskArgs(plan) + listOf(
                    goalText(goal.sessionId),
                    goalText(goal.goalId),
                    goalInteger(goal.revision),
                    goalText(variantId),
                    goalInteger(plan.attempt.startedAt.toEpochMilli()),
                ),
            )
            goal
        }
    }

    suspend fun update(plan: ChatGenerationPlan, variantId: String, status: ChatGoalStatus, at: Instant): ChatGoal {
        if (status !in ChatGoalRules.modelStatuses) goalConflict()
        return write {
            requirePrimary(plan, variantId)
            requireGoalWritableSession(plan.request.sessionId)
            val binding = readBinding(plan, variantId) ?: goalConflict()
            val before = requireGoal(plan.request.sessionId, binding.first, binding.second)
            if (before.status != ChatGoalStatus.ACTIVE) goalConflict()
            val updated = updateGoalStatus(before, status, at)
            execute(
                "UPDATE __android_chat_goal_turns SET revision=? WHERE task_id=? AND generation=? AND terminal=0",
                listOf(goalInteger(updated.revision)) + taskArgs(plan),
            )
            updated
        }
    }

    private fun SqlReadOperations.requirePrimary(plan: ChatGenerationPlan, variantId: String) {
        if (plan.goal == null || plan.slots.first().id != variantId) goalConflict()
        val live = query(
            """SELECT 1 FROM __android_chat_generation AS g JOIN __android_chat_generation_slots AS s
            ON g.task_id=s.task_id AND g.generation=s.generation WHERE g.task_id=? AND g.generation=?
            AND g.session_id=? AND g.state='running' AND s.variant_id=? AND s.position=0 AND s.state='streaming'
            """.trimIndent(),
            taskArgs(plan) + listOf(goalText(plan.request.sessionId), goalText(variantId)),
        ) { it.long(0) }.isNotEmpty()
        if (!live) goalConflict()
    }

    private fun SqlReadOperations.readBinding(plan: ChatGenerationPlan, variantId: String): Pair<String, Long>? = query(
        """SELECT goal_id,revision FROM __android_chat_goal_turns WHERE task_id=? AND generation=?
        AND session_id=? AND terminal=0 AND variant_id=?
        """.trimIndent(),
        taskArgs(plan) + listOf(goalText(plan.request.sessionId), goalText(variantId)),
    ) { it.text(0) to it.long(1) }.singleOrNull()

    private fun taskArgs(plan: ChatGenerationPlan) = listOf(goalText(plan.attempt.taskId.value), goalInteger(plan.attempt.generation))

    private suspend fun <T> write(body: SqlOperations.() -> T): T = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        database().transaction {
            active.ensureActive()
            body().also { active.ensureActive() }
        }
    }
}
