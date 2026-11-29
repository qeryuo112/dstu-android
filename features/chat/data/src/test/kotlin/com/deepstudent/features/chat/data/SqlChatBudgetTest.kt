package com.deepstudent.features.chat.data

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatBudgetPolicy
import com.deepstudent.features.chat.api.ChatBudgetSettlement
import com.deepstudent.features.chat.api.ChatBudgetSnapshot
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTokenPricing
import com.deepstudent.features.chat.api.ChatTreeLimits
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class SqlChatBudgetTest {
    private val temporary = Files.createTempDirectory("s311-sql-budget-").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val source = MigrationSource { project.resolve(it).readBytes() }
    private val startedAt = Instant.parse("2026-11-29T12:00:00Z")
    private val budget = ChatRunBudget("sess_s311", maxRounds = 1, treeLimits = ChatTreeLimits(maxTokens = ULong.MAX_VALUE))
    private val first = ChatBudgetAttempt(TaskId.parse("task_s311_first"), 1)
    private val next = ChatBudgetAttempt(TaskId.parse("task_s311_next"), 1)
    private val sql = SqlChatBudget(countingPolicy)

    @After fun cleanup() {
        temporary.deleteRecursively()
    }

    @Test fun identityPreventsDoubleReservationAndSettlementAcrossReopen() {
        open().use { database ->
            database.transaction {
                sql.reserve(this, budget, first, startedAt)
                sql.reserve(this, budget, first, startedAt)
            }
            val conflicting = assertThrows(DstuException::class.java) {
                database.transaction { sql.reserve(this, budget, next, startedAt) }
            }
            assertEquals("CHAT_BUDGET_IN_USE", conflicting.error.code)
        }
        open().use { database ->
            database.transaction {
                assertEquals(0.25, sql.settle(this, first, null, startedAt.plusSeconds(1)))
                assertNull(sql.settle(this, first, null, startedAt.plusSeconds(1)))
            }
        }
        open().use { database ->
            assertThrows(IllegalStateException::class.java) {
                database.transaction { sql.reserve(this, budget.copy(maxRounds = 9), next, startedAt.plusSeconds(2)) }
            }
            assertEquals(1L, database.query("SELECT rounds FROM __android_chat_budget") { it.long(0) }.single())
            val snapshot = database.query("SELECT limits_json FROM budget_snapshots") { it.text(0) }.single()
            assertEquals("{\"maxToolCalls\":200,\"maxTokens\":18446744073709551615,\"maxWallClockSecs\":1800}", snapshot)
            assertEquals(
                0L,
                database.query(
                    "SELECT COUNT(*) FROM __change_log WHERE table_name IN ('budget_snapshots','__android_chat_budget')",
                ) { it.long(0) }.single(),
            )
        }
    }

    private fun open() = DatabaseFactory.openShared(File(temporary, "chat_v2.db"), SharedDatabase.CHAT_V2, source).also(sql::initialize)

    private companion object {
        val countingPolicy = object : ChatBudgetPolicy {
            override fun reserve(snapshot: ChatBudgetSnapshot, now: Instant): ChatBudgetSnapshot {
                check(snapshot.spent.rounds < checkNotNull(snapshot.limits.maxRounds))
                return snapshot.copy(spent = snapshot.spent.copy(rounds = snapshot.spent.rounds + 1))
            }

            override fun settle(
                snapshot: ChatBudgetSnapshot,
                usage: ChatTurnUsage?,
                pricing: ChatTokenPricing?,
                now: Instant,
            ): ChatBudgetSettlement = ChatBudgetSettlement(snapshot, 0.25)
        }
    }
}
