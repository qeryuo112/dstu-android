package com.deepstudent.features.chat.data.goal

import com.deepstudent.core.common.error.DstuException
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
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.ChatGenerationPlanner
import com.deepstudent.features.chat.backend.application.ChatVariantOutcome
import com.deepstudent.features.chat.backend.application.ChatVariantPhase
import com.deepstudent.features.chat.backend.goal.ChatGoalCreation
import com.deepstudent.features.chat.backend.goal.ChatGoalTurn
import com.deepstudent.features.chat.data.SqlChatGenerationStore
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class SqlChatGoalReviewFollowupTest {
    private val root = Files.createTempDirectory("s323-review-sql").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val now = Instant.parse("2026-12-03T00:00:00Z")
    private val model = ChatGenerationModel("m", "cfg", JsonValue.Object.EMPTY)
    private val task = TaskId.parse("task_s323_review")
    private val readonly = listOf(
        "mode='subagent'" to "CHAT_READ_ONLY",
        "persist_status='archived'" to "CHAT_NOT_ACTIVE",
        "deleted_at='2026-12-03T00:00:00Z'" to "CHAT_NOT_ACTIVE",
    )

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun createUsesSharedWritableGuardForSubagentArchivedAndSoftDeletedSessions() = runBlocking {
        for ((index, state) in readonly.withIndex()) {
            open("create-$index").use { db ->
                seed(db)
                db.execute("UPDATE chat_v2_sessions SET ${state.first}")
                val goals = SqlChatGoalStore { db }
                val denied = runCatching { goals.create("sess_goal", "目标", null, now) }.exceptionOrNull()
                assertEquals(state.second, (denied as? DstuException)?.error?.code)
                assertNull(goals.get("sess_goal"))
                goals.clear("sess_goal", "goal_absent", 0L)
                assertEquals(0L, db.query("SELECT count(*) FROM chat_v2_goals") { it.long(0) }.single())
            }
        }
    }

    @Test fun allUserMutationsFenceReadonlySessionsWhileGetAndObserveRemainReadable() = runBlocking {
        for ((index, state) in readonly.withIndex()) {
            open("mutate-$index").use { db ->
                seed(db)
                val goals = SqlChatGoalStore { db }
                val original = goals.create("sess_goal", "目标", null, now)
                db.execute("UPDATE chat_v2_sessions SET ${state.first}")
                val operations: List<suspend () -> Unit> = listOf(
                    {
                        goals.edit("sess_goal", original.goalId, original.revision, "改写", 7L, now)
                        Unit
                    },
                    {
                        goals.pause("sess_goal", original.goalId, original.revision, now)
                        Unit
                    },
                    {
                        goals.resume("sess_goal", original.goalId, original.revision, now)
                        Unit
                    },
                    { goals.clear("sess_goal", original.goalId, original.revision) },
                )
                for (operation in operations) {
                    val denied = runCatching { operation() }.exceptionOrNull()
                    assertEquals(state.second, (denied as? DstuException)?.error?.code)
                    assertEquals(original, goals.get("sess_goal"))
                }
                assertEquals(original, goals.observe("sess_goal").first())
            }
        }
    }

    @Test fun creationAuthorizationWithoutBindingCannotReadAnUnassociatedGoal() = runBlocking {
        open("unbound").use { db ->
            seed(db)
            SqlChatGoalStore { db }.create("sess_goal", "不属于该轮的目标", null, now)
            val store = SqlChatGenerationStore({ db })
            val plan = plan(store, ChatGoalTurn(null, false, ChatGoalCreation(null)))
            store.begin(plan)
            store.start(plan, plan.slots.single(), now)
            val commands = SqlChatGoalCommands { db }
            assertNull(commands.get(plan, plan.slots.single().id))
            store.interrupt(task, 1L, now)
        }
    }

    @Test fun staleBoundGetDoesNotExposeEditedOrReplacedGoalData() = runBlocking {
        open("stale-get").use { db ->
            seed(db)
            val goals = SqlChatGoalStore { db }
            val original = goals.create("sess_goal", "目标", null, now)
            val store = SqlChatGenerationStore({ db })
            val plan = plan(store, ChatGoalTurn(original, true))
            store.begin(plan)
            store.start(plan, plan.slots.single(), now)
            val commands = SqlChatGoalCommands { db }
            val bound = commands.get(plan, plan.slots.single().id)!!
            assertEquals(original.goalId, bound.goalId)
            goals.edit("sess_goal", bound.goalId, bound.revision, "新私有设置", null, now)
            assertNull(commands.get(plan, plan.slots.single().id))
            db.execute("UPDATE chat_v2_goals SET goal_id='goal_replacement',objective='替换后的私有设置',updated_at_ms=updated_at_ms+1")
            assertNull(commands.get(plan, plan.slots.single().id))
            store.interrupt(task, 1L, now)
        }
    }

    @Test fun normalizedLongSumsSaturateAndCommitExactlyOnceAcrossRealReopen() = runBlocking {
        open("saturate").use { db ->
            seed(db)
            val goals = SqlChatGoalStore { db }
            val original = goals.create("sess_goal", "目标", null, now)
            val store = SqlChatGenerationStore({ db })
            val plan = plan(store, ChatGoalTurn(original, true), listOf(model, model))
            store.begin(plan)
            db.execute("UPDATE chat_v2_goals SET tokens_used=9223372036854775805,time_used_seconds=9223372036854775806")
            val counts = listOf(Long.MAX_VALUE - 1L, 11L)
            for ((index, slot) in plan.slots.withIndex()) {
                store.start(plan, slot, now)
                val total = counts[index]
                val usage = ChatTurnUsage(ChatTurnUsageMetadata("openai", "m", "cfg", "openai"), total - 1L, 1L, total)
                store.settle(plan, slot, ChatVariantOutcome(ChatVariantPhase.SUCCESS, usage), now.plusSeconds(3))
            }
            assertEquals(RuntimeState.COMPLETED, store.complete(plan, now.plusSeconds(3)))
            val settled = goals.get("sess_goal")!!
            assertEquals(Long.MAX_VALUE, settled.accounting.tokensUsed)
            assertEquals(Long.MAX_VALUE, settled.accounting.timeUsedSeconds)
            assertEquals(1L, settled.accounting.continuationCount)
            assertNotEquals(ChatGoalStatus.COMPLETE, settled.status)
            assertEquals("success", db.query("SELECT state FROM __android_chat_generation") { it.text(0) }.single())
            assertEquals(1L, db.query("SELECT terminal FROM __android_chat_goal_turns") { it.long(0) }.single())
            store.interrupt(task, 1L, now.plusSeconds(100))
            runCatching { store.complete(plan, now.plusSeconds(100)) }
            assertEquals(settled.accounting, goals.get("sess_goal")!!.accounting)
        }
        open("saturate").use { db ->
            val persisted = SqlChatGoalStore { db }.get("sess_goal")!!
            assertEquals(Long.MAX_VALUE, persisted.accounting.tokensUsed)
            assertEquals(Long.MAX_VALUE, persisted.accounting.timeUsedSeconds)
            assertTrue(persisted.accounting.tokensUsed >= 0L)
        }
    }

    private suspend fun plan(store: SqlChatGenerationStore, goal: ChatGoalTurn, models: List<ChatGenerationModel> = listOf(model)) =
        ChatGenerationPlanner.plan(
            store.source("sess_goal"),
            ChatGenerationRequest("review", "sess_goal", null, ChatGenerationIntent.Send("输入"), models),
            task,
            1L,
            now,
            goal,
        )

    private fun open(name: String) = DatabaseFactory.openShared(
        root.resolve("$name.db"),
        SharedDatabase.CHAT_V2,
        MigrationSource { project.resolve(it).readBytes() },
    )

    private suspend fun seed(db: SqlDatabase) {
        SqlChatRepository(db).save(
            ChatConversation(
                ChatSession("sess_goal", "chat", now.toString(), now.toString()),
                listOf(ChatMessage("msg_user", "sess_goal", "user", emptyList(), 1L)),
                emptyList(),
            ),
        )
    }
}
