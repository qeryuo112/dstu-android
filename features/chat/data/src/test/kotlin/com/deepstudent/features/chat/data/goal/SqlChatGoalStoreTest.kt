package com.deepstudent.features.chat.data.goal

import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class SqlChatGoalStoreTest {
    private val root = Files.createTempDirectory("s323-goal").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val now = Instant.parse("2026-12-03T00:00:00Z")
    private val session = "sess_goal"

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun positiveLongBudgetAndNullSurviveRealDatabaseReopen() = runBlocking {
        val identity = open().use { db ->
            seed(db)
            val store = SqlChatGoalStore { db }
            val goal = store.create(session, "  <资料> &  ", 9007199254740993L, now)
            assertEquals("<资料> &", goal.objective)
            assertEquals(1L, goal.accounting.tokenBudget!! - 9007199254740992L)
            assertEquals(ChatGoalStatus.ACTIVE, goal.status)
            assertFalse(goal.toString().contains("资料"))
            db.query("SELECT token_budget FROM chat_v2_goals WHERE session_id='sess_goal'") {
                assertFalse(it.isNull(0))
                assertEquals(9007199254740993L, it.long(0))
            }
            goal.goalId
        }
        open().use { db ->
            val store = SqlChatGoalStore { db }
            val persisted = store.get(session)!!
            assertEquals(identity, persisted.goalId)
            val updated = store.edit(session, identity, persisted.revision, "资料", null, now)
            assertNull(updated.accounting.tokenBudget)
            assertTrue(updated.revision > persisted.revision)
            db.query("SELECT token_budget FROM chat_v2_goals") { assertTrue(it.isNull(0)) }
            Unit
        }
    }

    @Test fun rejectsInvalidObjectiveAndNonpositiveBudgetWithoutCreatingRows() = runBlocking {
        open().use { db ->
            seed(db)
            val store = SqlChatGoalStore { db }
            for (objective in listOf(" ", "x\u0000y", "\uD800", "x".repeat(32769))) {
                assertTrue(runCatching { store.create(session, objective, null, now) }.isFailure)
            }
            for (budget in listOf(0L, -1L, Long.MIN_VALUE)) {
                assertTrue(runCatching { store.create(session, "目标", budget, now) }.isFailure)
            }
            assertEquals(0L, db.query("SELECT count(*) FROM chat_v2_goals") { it.long(0) }.single())
        }
    }

    @Test fun unfinishedGoalCannotBeReplacedAndStaleRevisionCannotPauseEditedGoal() = runBlocking {
        open().use { db ->
            seed(db)
            val store = SqlChatGoalStore { db }
            val first = store.create(session, "目标", null, now)
            assertTrue(runCatching { store.create(session, "另一个", null, now) }.isFailure)
            val edited = store.edit(session, first.goalId, first.revision, "已编辑", 20L, now)
            assertTrue(runCatching { store.pause(session, first.goalId, first.revision, now) }.isFailure)
            assertTrue(runCatching { store.pause(session, "goal_old", edited.revision, now) }.isFailure)
            assertEquals(ChatGoalStatus.ACTIVE, store.get(session)!!.status)
            val paused = store.pause(session, edited.goalId, edited.revision, now)
            assertEquals(ChatGoalStatus.PAUSED, paused.status)
            val resumed = store.resume(session, paused.goalId, paused.revision, now)
            assertEquals(ChatGoalStatus.ACTIVE, resumed.status)
            assertTrue(resumed.revision > paused.revision)
        }
    }

    @Test fun clearingMissingGoalIsIdempotentAndOldIdentityCannotClearReplacement() = runBlocking {
        open().use { db ->
            seed(db)
            val store = SqlChatGoalStore { db }
            store.clear(session, "goal_missing", 0L)
            val first = store.create(session, "目标", null, now)
            store.clear(session, first.goalId, first.revision)
            store.clear(session, first.goalId, first.revision)
            val replacement = store.create(session, "新目标", null, now)
            assertNotEquals(first.goalId, replacement.goalId)
            assertTrue(runCatching { store.clear(session, first.goalId, first.revision) }.isFailure)
            assertEquals(replacement.goalId, store.get(session)!!.goalId)
        }
    }

    private fun open() = DatabaseFactory.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations)

    private suspend fun seed(db: com.deepstudent.platform.database.SqlDatabase) {
        SqlChatRepository(db).save(
            ChatConversation(
                ChatSession(session, "chat", now.toString(), now.toString()),
                listOf(ChatMessage("msg_user", session, "user", listOf("blk_user"), 1)),
                listOf(ChatBlock("blk_user", "msg_user", "content", "success", 0, BlockDetails(content = "明确目标"))),
            ),
        )
    }
}
