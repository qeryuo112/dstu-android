package com.deepstudent.features.chat.data.goal

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.ChatGenerationPlanner
import com.deepstudent.features.chat.backend.application.ChatVariantOutcome
import com.deepstudent.features.chat.backend.application.ChatVariantPhase
import com.deepstudent.features.chat.backend.goal.ChatGoalTurn
import com.deepstudent.features.chat.data.SqlChatGenerationStore
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class SqlChatGoalGenerationTest {
    private val root = Files.createTempDirectory("s323-generation").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val now = Instant.parse("2026-12-03T00:00:00Z")
    private val session = "sess_goal"
    private val model = ChatGenerationModel("m", "cfg", JsonValue.Object.EMPTY)

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun wakeClaimsOnceSavesOnlyAssistantAndAccountsNormalizedUsageOnceAcrossReopen() = runBlocking {
        val identity = open().use { db ->
            seed(db)
            val goals = SqlChatGoalStore { db }
            val goal = goals.create(session, "目标", null, now)
            val store = SqlChatGenerationStore({ db })
            val plan = plan(store, goal)
            store.begin(plan)
            assertEquals(1L, goals.get(session)!!.accounting.continuationCount)
            assertEquals(1L, count(db, "chat_v2_messages WHERE role='user'"))
            assertTrue(runCatching { store.begin(plan) }.isFailure)
            val slot = plan.slots.single()
            store.start(plan, slot, now)
            store.settle(
                plan,
                slot,
                ChatVariantOutcome(
                    ChatVariantPhase.SUCCESS,
                    ChatTurnUsage(ChatTurnUsageMetadata("openai", "m", "cfg", "openai"), 7L, 4L, 11L),
                ),
                now.plusMillis(2999),
            )
            store.complete(plan, now.plusMillis(2999))
            val settled = goals.get(session)!!
            assertEquals(11L, settled.accounting.tokensUsed)
            assertEquals(2L, settled.accounting.timeUsedSeconds)
            store.interrupt(plan.attempt.taskId, 1L, now.plusSeconds(40))
            assertTrue(runCatching { store.complete(plan, now.plusSeconds(40)) }.isFailure)
            assertEquals(settled.accounting, goals.get(session)!!.accounting)
            goal.goalId
        }
        open().use { db ->
            val persisted = SqlChatGoalStore { db }.get(session)!!
            assertEquals(identity, persisted.goalId)
            assertEquals(11L, persisted.accounting.tokensUsed)
            assertEquals(2L, persisted.accounting.timeUsedSeconds)
            assertEquals(1L, persisted.accounting.continuationCount)
        }
    }

    @Test fun stalePausedEqualBudgetAndTwentiethWakeCannotCreateAssistantOrClaim() = runBlocking {
        open().use { db ->
            seed(db)
            val goals = SqlChatGoalStore { db }
            val original = goals.create(session, "目标", 9007199254740993L, now)
            val store = SqlChatGenerationStore({ db })
            val stale = plan(store, original)
            val paused = goals.pause(session, original.goalId, original.revision, now)
            assertTrue(runCatching { store.begin(stale) }.isFailure)
            assertTrue(runCatching { store.begin(plan(store, paused)) }.isFailure)
            val active = goals.resume(session, paused.goalId, paused.revision, now)
            db.execute("UPDATE chat_v2_goals SET tokens_used=9007199254740993 WHERE session_id='sess_goal'")
            assertTrue(runCatching { store.begin(plan(store, goals.get(session)!!)) }.isFailure)
            db.execute("UPDATE chat_v2_goals SET tokens_used=0,continuation_count=20 WHERE session_id='sess_goal'")
            assertTrue(runCatching { store.begin(plan(store, goals.get(session)!!)) }.isFailure)
            assertEquals(0L, count(db, "chat_v2_messages WHERE role='assistant'"))
            assertEquals(20L, goals.get(session)!!.accounting.continuationCount)
            assertEquals(active.goalId, goals.get(session)!!.goalId)
        }
    }

    @Test fun failedAssistantInsertRollsBackContinuationCountAndBinding() = runBlocking {
        open().use { db ->
            seed(db)
            val goals = SqlChatGoalStore { db }
            val goal = goals.create(session, "目标", null, now)
            val store = SqlChatGenerationStore({ db })
            val plan = plan(store, goal)
            db.execute(
                """CREATE TRIGGER reject_goal_assistant BEFORE INSERT ON chat_v2_messages
                WHEN NEW.role='assistant' BEGIN SELECT RAISE(ABORT,'fixture rollback'); END
                """.trimIndent(),
            )
            assertTrue(runCatching { store.begin(plan) }.isFailure)
            assertEquals(0L, goals.get(session)!!.accounting.continuationCount)
            assertEquals(0L, count(db, "__android_chat_goal_turns"))
            assertEquals(1L, count(db, "chat_v2_messages"))
        }
    }

    @Test fun processDeathInterruptsOnlyBoundGoalAndOldTerminalCannotTouchReplacement() = runBlocking {
        val task = TaskId.parse("task_s323_wake")
        open().use { db ->
            seed(db)
            val goals = SqlChatGoalStore { db }
            val first = goals.create(session, "目标", null, now)
            val store = SqlChatGenerationStore({ db })
            store.begin(plan(store, first))
        }
        open().use { db ->
            val store = SqlChatGenerationStore({ db })
            store.interrupt(task, 1L, now.plusSeconds(2))
            val goals = SqlChatGoalStore { db }
            val interrupted = goals.get(session)!!
            assertEquals(ChatGoalStatus.BLOCKED, interrupted.status)
            goals.clear(session, interrupted.goalId, interrupted.revision)
            val replacement = goals.create(session, "新目标", null, now.plusSeconds(3))
            store.interrupt(task, 1L, now.plusSeconds(9))
            assertEquals(replacement, goals.get(session))
        }
    }

    private suspend fun plan(store: SqlChatGenerationStore, goal: ChatGoal) = ChatGenerationPlanner.plan(
        store.source(session),
        ChatGenerationRequest("wake", session, null, ChatGenerationIntent.Send("续轮占位"), listOf(model)),
        TaskId.parse("task_s323_wake"),
        1L,
        now,
        goal = ChatGoalTurn(goal, wake = true),
    )

    private fun open() = DatabaseFactory.openShared(
        root.resolve("chat_v2.db"),
        SharedDatabase.CHAT_V2,
        MigrationSource { project.resolve(it).readBytes() },
    )

    private fun count(db: SqlDatabase, table: String) = db.query("SELECT count(*) FROM $table") { it.long(0) }.single()

    private suspend fun seed(db: SqlDatabase) {
        SqlChatRepository(db).save(
            ChatConversation(
                ChatSession(session, "chat", now.toString(), now.toString()),
                listOf(ChatMessage("msg_user", session, "user", emptyList(), 1)),
                emptyList(),
            ),
        )
    }
}
