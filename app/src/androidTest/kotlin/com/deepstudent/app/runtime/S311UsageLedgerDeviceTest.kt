package com.deepstudent.app.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatStreamPhase
import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.chat.api.ChatUsageDailySummary
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.time.LocalDate

/**
 * Device assertions for the usage ledger: HTTP rejection keeps it empty, explicit zero and unknown
 * auxiliary counts stay distinct, and the formal daily reader matches the frozen SELECT over the
 * same UTC range that the formal calls were written to.
 */
@RunWith(AndroidJUnit4::class)
class S311UsageLedgerDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as DstuApplication

    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", instrumentation.targetContext.packageName)
    }

    @Test fun httpRejectionWithoutOutputKeepsTheLedgerEmpty(): Unit = runBlocking {
        withPeer(MockResponse().setResponseCode(500)) { peer ->
            val task = start(peer)
            assertEquals(ChatStreamPhase.Failed, observe(task))
            assertTrue(usageRows(task).isEmpty())
        }
    }

    @Test fun explicitZeroAndUnknownAuxiliaryCountsStayDistinguished(): Unit = runBlocking {
        withPeer(response(FIRST + USAGE_ZERO + DONE)) { peer ->
            val task = start(peer)
            assertEquals(ChatStreamPhase.Completed, observe(task))
            assertEquals(listOf("api", "success", "11", "4", "15"), usageRows(task).single())
            val cached = chatUsageDatabase().query(
                "SELECT cached_tokens FROM llm_usage_logs WHERE session_id=?",
                listOf(SqlValue.Text(session(task))),
            ) { it.long(0) }.single()
            assertEquals(0L, cached)
            val reasoning = chatUsageDatabase().query(
                "SELECT reasoning_tokens FROM llm_usage_logs WHERE session_id=?",
                listOf(SqlValue.Text(session(task))),
            ) { row -> if (row.isNull(0)) null else row.long(0) }.single()
            assertNull(reasoning)
        }
    }

    @Test fun providerErrorKeepsReportedCacheReadsAndWritesExactlyOnce(): Unit = runBlocking {
        withPeer(response(USAGE_WITH_WRITE + FIRST + ERROR_FRAME)) { peer ->
            val task = start(peer)
            assertEquals(ChatStreamPhase.Failed, observe(task))
            val expected = listOf(listOf("api", "error", "11", "4", "15"))
            assertEquals(expected, usageRows(task))
            val cache = chatUsageDatabase().query(
                "SELECT cached_tokens,cache_write_tokens FROM llm_usage_logs WHERE session_id=?",
                listOf(SqlValue.Text(session(task))),
            ) { it.long(0) to it.long(1) }.single()
            assertEquals(3L to 2L, cache)
            app.runtime().startup.recover()
            assertEquals(expected, usageRows(task))
        }
    }

    @Test fun formalDailyReaderMatchesFrozenSelectOverUtcRange(): Unit = runBlocking {
        val apiTask = withPeer(response(FIRST + USAGE + DONE)) { peer ->
            start(peer).also { assertEquals(ChatStreamPhase.Completed, observe(it)) }
        }
        val heuristicTask = withPeer(response(FIRST + DONE)) { peer ->
            start(peer).also { assertEquals(ChatStreamPhase.Completed, observe(it)) }
        }
        val written = chatUsageDatabase().query(
            "SELECT session_id,date_key FROM llm_usage_logs WHERE session_id IN (?,?)",
            listOf(SqlValue.Text(session(apiTask)), SqlValue.Text(session(heuristicTask))),
        ) { it.text(0) to it.text(1) }
        assertEquals(2, written.size)
        val dates = written.map { LocalDate.parse(it.second) }.distinct().sorted()
        val viaPort = app.storage().chatUsageDays.read(dates.first(), dates.last())
        val frozen = chatUsageDatabase().query(
            FROZEN_DAILY_SQL,
            listOf(SqlValue.Text(dates.first().toString()), SqlValue.Text(dates.last().toString())),
        ) { row ->
            ChatUsageDailySummary(
                date = LocalDate.parse(row.text(0)),
                requestCount = row.long(1),
                successCount = row.long(2),
                errorCount = row.long(3),
                totalPromptTokens = row.long(4),
                totalCompletionTokens = row.long(5),
                totalTokens = row.long(6),
                totalEstimatedCostUsd = if (row.isNull(7)) null else row.double(7),
            )
        }
        assertEquals(frozen, viaPort)
        val low = dates.first().toString()
        val high = dates.last().toString()
        assertTrue(written.all { it.second in low..high })
        assertTrue(viaPort.sumOf { it.totalTokens } >= 27L)
    }

    private suspend fun observe(task: TaskId) = withTimeout(15_000) {
        app.runtime().chatStreams.observe(task).first { it.phase != ChatStreamPhase.Running }.phase
    }

    private suspend fun start(peer: MockWebServer): TaskId {
        val runtime = app.runtime()
        return runtime.chatStreams.start(
            ChatStreamRequest(
                peer.url("/v1/chat/completions").toString(),
                "本机请求",
                model = "fixture-chat",
                confirmation = fixtureModel(peer.url("/v1/chat/completions").toString(), "fixture-chat"),
            ),
        )
    }

    private suspend fun usageRows(task: TaskId): List<List<String>> = chatUsageDatabase().query(
        "SELECT token_source,status,prompt_tokens,completion_tokens,total_tokens FROM llm_usage_logs WHERE session_id=?",
        listOf(SqlValue.Text(session(task))),
    ) { row -> listOf(row.text(0), row.text(1), row.long(2).toString(), row.long(3).toString(), row.long(4).toString()) }

    private suspend fun chatUsageDatabase() = app.storage().chatUsageDatabase()

    private fun session(task: TaskId) = "sess_${task.value.removePrefix("task_")}"

    private suspend fun <T> withPeer(fixture: MockResponse, block: suspend (MockWebServer) -> T): T {
        MockWebServer().use { peer ->
            peer.start(InetAddress.getByName("127.0.0.1"), 0)
            peer.enqueue(fixture)
            return block(peer)
        }
    }

    private fun response(body: String) = MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body)

    companion object {
        private const val FIRST = "data: {\"choices\":[{\"delta\":{\"content\":\"第一段\"}}]}\n\n"
        private const val USAGE = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":4," +
            "\"total_tokens\":15,\"prompt_tokens_details\":{\"cached_tokens\":3}}}\n\n"
        private const val USAGE_ZERO = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":4," +
            "\"total_tokens\":15,\"prompt_tokens_details\":{\"cached_tokens\":0}}}\n\n"
        private const val USAGE_WITH_WRITE = "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":4," +
            "\"total_tokens\":15,\"prompt_tokens_details\":{\"cached_tokens\":3,\"cache_write_tokens\":2}}}\n\n"
        private const val ERROR_FRAME = "data: {\"error\":{\"code\":\"fixture\",\"message\":\"fixture rejected\"}}\n\n"
        private const val DONE = "data: [DONE]\n\n"

        /** Frozen desktop `getDailySummary` SELECT used only to cross-check the formal reader. */
        private const val FROZEN_DAILY_SQL = """SELECT date_key, COUNT(*) AS call_count,
            SUM(CASE WHEN status = 'success' THEN 1 ELSE 0 END) AS success_count,
            SUM(CASE WHEN status = 'error' THEN 1 ELSE 0 END) AS error_count,
            SUM(prompt_tokens) AS total_prompt_tokens,
            SUM(completion_tokens) AS total_completion_tokens,
            SUM(total_tokens) AS total_tokens,
            SUM(cost_estimate) AS total_cost_estimate
           FROM llm_usage_logs
          WHERE date_key >= ? AND date_key <= ?
          GROUP BY date_key
          ORDER BY date_key DESC"""
    }
}
