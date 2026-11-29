package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate

/** Real SQLite tests over the frozen llm_usage migrations for the read-only daily reader. */
class SqlChatUsageDailyReaderTest {
    private val root = Files.createTempDirectory("s311-usage-daily-").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val source = MigrationSource { project.resolve(it).readBytes() }
    private val usageFile = File(root, "llm_usage.db")

    @After fun cleanup() {
        root.deleteRecursively()
    }

    private fun openUsage(): SqlDatabase = DatabaseFactory.openShared(usageFile, SharedDatabase.LLM_USAGE, source)

    private fun insertLog(
        db: SqlDatabase,
        id: String,
        timestamp: String,
        status: String = "success",
        prompt: Long = 100,
        completion: Long = 50,
        cost: Double? = null,
    ) {
        val values = mutableListOf<SqlValue>(
            SqlValue.Text(id), SqlValue.Text(timestamp), SqlValue.Text("openai"), SqlValue.Text("gpt-test"),
            SqlValue.Integer(prompt), SqlValue.Integer(completion), SqlValue.Integer(prompt + completion),
            if (cost == null) SqlValue.Null else SqlValue.Real(cost), SqlValue.Text(status),
        )
        db.execute(
            """INSERT INTO llm_usage_logs(
                id,timestamp,provider,model,prompt_tokens,completion_tokens,total_tokens,
                cost_estimate,status,caller_type
            ) VALUES(?,?,?,?,?,?,?,?,?,'chat_v2')""",
            values,
        )
    }

    @Test fun dailyBoundsAreInclusiveDescendingAndCountCancelWithTokens() = runBlocking {
        openUsage().use { db ->
            insertLog(db, "u1", "2026-11-28T23:59:59.000Z")
            insertLog(db, "u2", "2026-11-29T00:00:00.000Z", status = "cancelled", prompt = 10, completion = 5)
            insertLog(db, "u3", "2026-11-29T08:00:00.000Z", status = "error", prompt = 20, completion = 10)
            insertLog(db, "u4", "2026-11-29T09:00:00.000Z", prompt = 7, completion = 3)
            insertLog(db, "u5", "2026-11-30T00:00:01.000Z")

            val days = SqlChatUsageDailyReader(db).read(LocalDate.parse("2026-11-29"), LocalDate.parse("2026-11-29"))

            assertEquals(1, days.size)
            val day = days.single()
            assertEquals(LocalDate.parse("2026-11-29"), day.date)
            // The 23:59:59 call belongs to the previous day; cancelled still counts and carries tokens.
            assertEquals(3L, day.requestCount)
            assertEquals(1L, day.successCount)
            assertEquals(1L, day.errorCount)
            assertEquals(37L, day.totalPromptTokens)
            assertEquals(18L, day.totalCompletionTokens)
            assertEquals(55L, day.totalTokens)
        }
    }

    @Test fun dayOrderIsDescendingAcrossUtcTransitionAndRangeCoversBothEnds() = runBlocking {
        openUsage().use { db ->
            insertLog(db, "a", "2026-11-27T12:00:00.000Z", prompt = 1, completion = 1)
            insertLog(db, "b", "2026-11-28T00:30:00.000Z", prompt = 2, completion = 2)
            insertLog(db, "c", "2026-11-28T23:59:59.999Z", prompt = 4, completion = 4)
            insertLog(db, "d", "2026-11-29T01:00:00.000Z", prompt = 8, completion = 8)

            val days = SqlChatUsageDailyReader(db).read(LocalDate.parse("2026-11-27"), LocalDate.parse("2026-11-29"))

            assertEquals(listOf("2026-11-29", "2026-11-28", "2026-11-27"), days.map { it.date.toString() })
            assertEquals(1L, days[0].requestCount)
            // 00:30 and 23:59:59 UTC are both day 2026-11-28 via the stored date_key.
            assertEquals(2L, days[1].requestCount)
            assertEquals(6L, days[1].totalPromptTokens)
            assertEquals(1L, days[2].requestCount)
        }
    }

    @Test fun costIsNullWhenUnreportedAndKeepsExplicitZero() = runBlocking {
        openUsage().use { db ->
            insertLog(db, "none1", "2026-03-01T10:00:00.000Z")
            insertLog(db, "none2", "2026-03-01T11:00:00.000Z", cost = 0.0)
            insertLog(db, "priced1", "2026-03-02T10:00:00.000Z", cost = 0.005)
            insertLog(db, "priced2", "2026-03-02T11:00:00.000Z", cost = 0.0025)

            val days = SqlChatUsageDailyReader(db).read(LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-02"))

            assertEquals(2, days.size)
            assertEquals(LocalDate.parse("2026-03-02"), days[0].date)
            // Mixed null and explicit 0.0: SUM(cost_estimate) ignores NULL, so the day reports 0.0.
            assertEquals(0.0, days[1].totalEstimatedCostUsd!!, 0.0)
            assertEquals(0.0075, days[0].totalEstimatedCostUsd!!, 1e-12)
        }
        openUsage().use { db ->
            insertLog(db, "only-null", "2026-03-03T10:00:00.000Z")
            val days = SqlChatUsageDailyReader(db).read(LocalDate.parse("2026-03-03"), LocalDate.parse("2026-03-03"))
            assertNull(days.single().totalEstimatedCostUsd)
        }
    }

    @Test fun readNeverTouchesDailyTableOrChangeLog() = runBlocking {
        openUsage().use { db ->
            insertLog(db, "u1", "2026-11-29T10:00:00.000Z")
            insertLog(db, "u2", "2026-11-29T11:00:00.000Z", status = "error")
            val changes = db.query("SELECT COUNT(*) FROM __change_log") { it.long(0) }.single()
            val reader = SqlChatUsageDailyReader(db)
            val day = LocalDate.parse("2026-11-29")
            repeat(3) { assertEquals(2L, reader.read(day, day).single().requestCount) }

            assertEquals(2L, db.query("SELECT COUNT(*) FROM llm_usage_logs") { it.long(0) }.single())
            assertEquals(0L, db.query("SELECT COUNT(*) FROM llm_usage_daily") { it.long(0) }.single())
            assertEquals(changes, db.query("SELECT COUNT(*) FROM __change_log") { it.long(0) }.single())
        }
    }

    @Test fun emptyRangeAndInvertedRangeBehave() = runBlocking {
        openUsage().use { db ->
            insertLog(db, "u1", "2026-11-29T10:00:00.000Z")
            val reader = SqlChatUsageDailyReader(db)
            assertTrue(reader.read(LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-02")).isEmpty())
            try {
                reader.read(LocalDate.parse("2026-11-29"), LocalDate.parse("2026-11-28"))
                throw IllegalStateException("inverted range must fail")
            } catch (expected: IllegalArgumentException) {
                assertEquals("usage day range must not be inverted", expected.message)
            }
        }
    }

    @Test fun cancelledCallerPropagatesAndAllTracesStayRedacted() = runBlocking {
        openUsage().use { db ->
            insertLog(db, "u1", "2026-11-29T10:00:00.000Z")
            insertLog(db, "u2", "2026-11-29T11:00:00.000Z", status = "cancelled")
            val events = mutableListOf<LogRecord>()
            val logger = object : Logger {
                override fun log(record: LogRecord) {
                    events.add(record)
                }
            }
            val reader = SqlChatUsageDailyReader(db, logger)
            val day = LocalDate.parse("2026-11-29")
            assertEquals(1, reader.read(day, day).size)

            val job = Job()
            val outcome = runCatching {
                withContext(Dispatchers.IO + job) {
                    job.cancel()
                    reader.read(day, day)
                }
            }
            assertTrue(outcome.exceptionOrNull() is CancellationException)

            val record = events.single()
            assertEquals("chat.usage_daily.read", record.event)
            assertEquals(setOf("owner", "database", "days", "status", "durationMillis"), record.fields.keys().toSet())
            assertEquals(JsonValue.Text("llm_usage"), record.fields["database"])
            assertEquals(JsonValue.Text("completed"), record.fields["status"])
        }
    }
}
