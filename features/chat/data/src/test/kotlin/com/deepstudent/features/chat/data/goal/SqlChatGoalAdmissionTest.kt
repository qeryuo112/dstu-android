package com.deepstudent.features.chat.data.goal

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.ChatGenerationPlanner
import com.deepstudent.features.chat.backend.goal.ChatGoalTurn
import com.deepstudent.features.chat.data.SqlChatGenerationStore
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class SqlChatGoalAdmissionTest {
    private val root = Files.createTempDirectory("s323-admission").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val now = Instant.parse("2026-12-03T00:00:00Z")
    private val model = ChatGenerationModel("m", "cfg", JsonValue.Object.EMPTY)

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun concurrentDifferentTasksClaimExactlyOneWakeOnTheSameFile() = runBlocking {
        open().use { left ->
            seed(left)
            val goals = SqlChatGoalStore { left }
            val goal = goals.create("sess_goal", "目标", null, now)
            open().use { right ->
                val stores = listOf(SqlChatGenerationStore({ left }), SqlChatGenerationStore({ right }))
                val plans = stores.mapIndexed { i, store -> plan(store, goal, "task_s323_race_$i") }
                val gate = CompletableDeferred<Unit>()
                val results = coroutineScope {
                    val jobs = stores.mapIndexed { i, store ->
                        async(Dispatchers.Default) {
                            gate.await()
                            runCatching { store.begin(plans[i]) }
                        }
                    }
                    gate.complete(Unit)
                    jobs.awaitAll()
                }
                assertEquals(1, results.count { it.isSuccess })
                assertEquals(1L, goals.get("sess_goal")!!.accounting.continuationCount)
                assertEquals(1L, left.query("SELECT count(*) FROM chat_v2_messages WHERE role='assistant'") { it.long(0) }.single())
                assertEquals(1L, left.query("SELECT count(*) FROM __android_chat_goal_turns") { it.long(0) }.single())
                val winner = plans[results.indexOfFirst { it.isSuccess }]
                stores.first().interrupt(winner.attempt.taskId, 1L, now.plusSeconds(1))
                assertEquals(0L, left.query("SELECT count(*) FROM __android_chat_generation WHERE state='running'") { it.long(0) }.single())
            }
        }
    }

    @Test fun oneTokenBelowTwoToTheFiftyThirdPlusOneIsStillEligible() = runBlocking {
        open().use { db ->
            seed(db)
            val goals = SqlChatGoalStore { db }
            goals.create("sess_goal", "目标", 9007199254740993L, now)
            db.execute("UPDATE chat_v2_goals SET tokens_used=9007199254740992")
            val eligible = goals.get("sess_goal")!!
            assertEquals(1L, eligible.accounting.remainingTokens)
            val store = SqlChatGenerationStore({ db })
            val plan = plan(store, eligible, "task_s323_exact")
            store.begin(plan)
            assertEquals(1L, goals.get("sess_goal")!!.accounting.continuationCount)
            store.interrupt(plan.attempt.taskId, 1L, now)
            assertEquals(9007199254740992L, goals.get("sess_goal")!!.accounting.tokensUsed)
        }
    }

    @Test fun siblingVariantAndEditedEpochRejectOldModelWritesAndTerminalCannotOverwriteWaitingState() = runBlocking {
        open().use { db ->
            seed(db)
            val goals = SqlChatGoalStore { db }
            val goal = goals.create("sess_goal", "目标", null, now)
            val store = SqlChatGenerationStore({ db })
            val plan = plan(store, goal, "task_s323_primary", listOf(model, model))
            store.begin(plan)
            plan.slots.forEach { store.start(plan, it, now) }
            val commands = SqlChatGoalCommands { db }
            assertTrue(runCatching { commands.update(plan, plan.slots[1].id, ChatGoalStatus.COMPLETE, now) }.isFailure)
            assertTrue(runCatching { commands.update(plan, plan.slots[0].id, ChatGoalStatus.PAUSED, now) }.isFailure)
            val waiting = commands.update(plan, plan.slots[0].id, ChatGoalStatus.WAITING_USER, now)
            val edited = goals.edit("sess_goal", waiting.goalId, waiting.revision, "已改写目标", null, now)
            assertTrue(runCatching { commands.update(plan, plan.slots[0].id, ChatGoalStatus.COMPLETE, now) }.isFailure)
            store.interrupt(plan.attempt.taskId, 1L, now.plusSeconds(2))
            assertEquals(ChatGoalStatus.WAITING_USER, goals.get("sess_goal")!!.status)
            assertEquals(edited.objective, goals.get("sess_goal")!!.objective)
            assertTrue(runCatching { commands.get(plan, plan.slots[0].id) }.isFailure)
        }
    }

    private suspend fun plan(
        store: SqlChatGenerationStore,
        goal: ChatGoal,
        task: String,
        models: List<ChatGenerationModel> = listOf(model),
    ) = ChatGenerationPlanner.plan(
        store.source("sess_goal"),
        ChatGenerationRequest(task, "sess_goal", null, ChatGenerationIntent.Send("续轮"), models),
        TaskId.parse(task),
        1L,
        now,
        ChatGoalTurn(goal, true),
    )

    private fun open() = DatabaseFactory.openShared(
        root.resolve("chat.db"),
        SharedDatabase.CHAT_V2,
        MigrationSource { project.resolve(it).readBytes() },
    )

    private suspend fun seed(db: SqlDatabase) {
        SqlChatRepository(db).save(
            ChatConversation(
                ChatSession("sess_goal", "chat", now.toString(), now.toString()),
                listOf(ChatMessage("msg_user", "sess_goal", "user", emptyList(), 1)),
                emptyList(),
            ),
        )
    }
}
