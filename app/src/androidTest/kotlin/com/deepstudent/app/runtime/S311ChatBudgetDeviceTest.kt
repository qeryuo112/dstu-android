package com.deepstudent.app.runtime

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatStreamPhase
import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.chat.api.ChatTokenPricing
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class S311ChatBudgetDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app get() = DstuApplication.from(instrumentation.targetContext)
    private val marker get() = File(app.filesDir, "s311-budget-reopen")

    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", instrumentation.targetContext.packageName)
    }

    @Test fun oneRoundIsAcceptedAndSecondRoundCannotTouchNetwork(): Unit = runBlocking {
        withPeer { peer ->
            val root = newRoot()
            val first = submit(peer, root, maxRounds = 1)
            assertEquals(ChatStreamPhase.Completed, observe(first))
            val denied = submit(peer, root, maxRounds = 1)
            assertEquals(ChatStreamPhase.Failed, observe(denied))
            assertEquals(emptyList<Double?>(), usageCost(denied))
            assertEquals(1, peer.requestCount)
        }
    }

    @Test fun costLimitBlocksAnotherCallAtTheExactBoundary(): Unit = runBlocking {
        withPeer { peer ->
            val root = newRoot()
            val first = submit(peer, root, maxRounds = 5, maxCostMicros = 28)
            assertEquals(ChatStreamPhase.Completed, observe(first))
            assertEquals(0.000028, checkNotNull(usageCost(first).single()), 1e-12)
            val denied = submit(peer, root, maxRounds = 5, maxCostMicros = 28)
            assertEquals(ChatStreamPhase.Failed, observe(denied))
            assertEquals(emptyList<Double?>(), usageCost(denied))
            assertEquals(1, peer.requestCount)
        }
    }

    @Test fun zeroCostLimitIsNotInterpretedAsUnlimited(): Unit = runBlocking {
        withPeer { peer ->
            val denied = submit(peer, newRoot(), maxRounds = 5, maxCostMicros = 0)
            assertEquals(ChatStreamPhase.Failed, observe(denied))
            assertEquals(0, peer.requestCount)
            assertEquals(emptyList<Double?>(), usageCost(denied))
        }
    }

    @Test fun costLimitedTurnWithNoConfirmedPriceSendsNothing(): Unit = runBlocking {
        withPeer { peer ->
            val budget = ChatRunBudget(newRoot(), maxRounds = 5, maxCostMicrosUsd = 28)
            val denied = start(peer, budget)
            assertEquals(ChatStreamPhase.Failed, observe(denied))
            assertEquals(0, peer.requestCount)
            assertEquals(emptyList<Double?>(), usageCost(denied))
        }
    }

    @Test fun saveChargedBudgetForIndependentProcessReopen(): Unit = runBlocking {
        withPeer { peer ->
            val root = newRoot()
            val first = submit(peer, root, maxRounds = 1, maxCostMicros = 28)
            assertEquals(ChatStreamPhase.Completed, observe(first))
            assertEquals(0.000028, checkNotNull(usageCost(first).single()), 1e-12)
            val (limits, spent) = budgetSnapshot(root)
            assertEquals(setOf("maxToolCalls", "maxTokens", "maxWallClockSecs"), limits.keys().toSet())
            assertEquals(setOf("toolCalls", "tokensIn", "tokensOut", "wallClockSecs", "createdAtUnix"), spent.keys().toSet())
            assertEquals(12L, JsonFields.integer(spent, "tokensIn"))
            assertEquals(8L, JsonFields.integer(spent, "tokensOut"))
            assertEquals(
                0L,
                app.storage().chatDatabase().query(
                    "SELECT COUNT(*) FROM __change_log WHERE table_name IN ('budget_snapshots','__android_chat_budget')",
                ) { it.long(0) }.single(),
            )
            assertEquals(1, peer.requestCount)
            marker.writeText("$root\n${Process.myPid()}\n${first.value}\n")
        }
    }

    @Test fun newProcessKeepsSpentBudgetAndCannotResetItWithLargerLimits(): Unit = runBlocking {
        val (root, writer, originalTask) = marker.readLines()
        assertNotEquals(writer.toInt(), Process.myPid())
        assertEquals(0.000028, checkNotNull(usageCost(TaskId.parse(originalTask)).single()), 1e-12)
        withPeer { peer ->
            val denied = submit(peer, root, maxRounds = 12, maxCostMicros = 1_000_000)
            assertEquals(ChatStreamPhase.Failed, observe(denied))
            assertEquals(0, peer.requestCount)
            assertEquals(emptyList<Double?>(), usageCost(denied))
        }
        assertTrue(marker.delete())
    }

    private suspend fun submit(peer: MockWebServer, root: String, maxRounds: Long, maxCostMicros: Long? = null): TaskId {
        val budget = ChatRunBudget(root, maxRounds, maxCostMicros, pricing = rates.takeIf { maxCostMicros != null })
        return start(peer, budget)
    }

    private suspend fun start(peer: MockWebServer, budget: ChatRunBudget): TaskId = app.runtime().chatStreams.start(
        ChatStreamRequest(
            peer.url("/v1/chat/completions").toString(),
            "预算测试",
            model = "fixture-budget",
            budget = budget,
            confirmation = fixtureModel(peer.url("/v1/chat/completions").toString(), "fixture-budget"),
        ),
    )

    private suspend fun observe(task: TaskId) = withTimeout(15_000) {
        app.runtime().chatStreams.observe(task).first { it.phase != ChatStreamPhase.Running }.phase
    }

    private suspend fun usageCost(task: TaskId) = app.storage().chatUsageDatabase().query(
        "SELECT cost_estimate FROM llm_usage_logs WHERE run_id=?",
        listOf(SqlValue.Text(task.value)),
    ) { if (it.isNull(0)) null else it.double(0) }

    private suspend fun budgetSnapshot(root: String) = app.storage().chatDatabase().query(
        "SELECT limits_json,usage_json FROM budget_snapshots WHERE root_id=?",
        listOf(SqlValue.Text(root)),
    ) { JsonValue.parseObject(it.text(0)) to JsonValue.parseObject(it.text(1)) }.single()

    private suspend fun withPeer(block: suspend (MockWebServer) -> Unit) {
        MockWebServer().use { peer ->
            peer.start(InetAddress.getByName("127.0.0.1"), 0)
            repeat(2) {
                peer.enqueue(
                    MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"样本\"}}]}\n\n" +
                            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":8}}\n\n" +
                            "data: [DONE]\n\n",
                    ),
                )
            }
            block(peer)
        }
    }

    private fun newRoot() = "sess_${UUID.randomUUID()}"

    private companion object {
        val rates = ChatTokenPricing(inputMicrosPerMillion = 1_000_000, outputMicrosPerMillion = 2_000_000)
    }
}
