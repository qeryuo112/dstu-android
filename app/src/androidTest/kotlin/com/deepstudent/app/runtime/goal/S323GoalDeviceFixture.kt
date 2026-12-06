package com.deepstudent.app.runtime.goal

import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.MainRuntimeResources
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.chatConversation
import com.deepstudent.app.runtime.replayMetadata
import com.deepstudent.app.script.awaitTerminal
import com.deepstudent.app.script.awaitToolTicket
import com.deepstudent.app.storage.MainStorageResources
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatHistoryView
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalOperations
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.goal.LOCAL_GOAL_TOOLS
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseRegistry
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeEventType
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.net.InetAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

internal suspend fun withS323GoalDevice(run: suspend S323GoalDeviceFixture.() -> Unit) = withContext(Dispatchers.IO) {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assertEquals("com.deepstudent.app.s2device", context.packageName)
    assertTrue("instrumentation must run as the isolated app UID", Process.myUid() >= 10_000)
    assertEquals(context.applicationInfo.uid, Process.myUid())
    val app = DstuApplication.from(context)
    val fixture = S323GoalDeviceFixture(app, app.runtime(), app.chatConversation(), app.chatGoals(), app.storage())
    var failure: Throwable? = null
    try {
        fixture.seed()
        fixture.run()
    } catch (thrown: Throwable) {
        failure = thrown
        throw thrown
    } finally {
        withContext(NonCancellable) {
            val cleanup = runCatching { fixture.close() }.exceptionOrNull()
            if (cleanup != null) failure?.addSuppressed(cleanup) ?: throw cleanup
        }
    }
}

internal class S323GoalDeviceFixture(
    val app: DstuApplication,
    private val runtime: MainRuntimeResources,
    val ports: ChatConversationPorts,
    val goals: ChatGoalOperations,
    private val storage: MainStorageResources,
) {
    val sessionId = "sess_s323_${UUID.randomUUID()}"
    val chat = storage.chatDatabase()
    private val sessionArg = listOf(SqlValue.Text(sessionId))
    private val peers = mutableListOf<AutoCloseable>()

    suspend fun seed() {
        val at = Instant.now().toString()
        val userId = "msg_$sessionId"
        val blockId = "blk_$sessionId"
        storage.chatRepository.save(
            ChatConversation(
                ChatSession(sessionId, "chat", at, at),
                listOf(ChatMessage(userId, sessionId, "user", listOf(blockId), 1)),
                listOf(ChatBlock(blockId, userId, "content", "success", 0, BlockDetails(content = S323_DEVICE_SEED))),
            ),
        )
    }

    fun peer(vararg replies: MockResponse) = scriptedPeer(replies.map { { it } })

    fun scriptedPeer(replies: List<() -> MockResponse>) = MockWebServer().apply {
        peers += this
        val next = AtomicInteger()
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                replies.getOrNull(next.getAndIncrement())?.invoke() ?: MockResponse().setResponseCode(400)
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
    }

    fun heldPeer(reply: ProviderReplayReply) = ProviderReplayPeer(reply).also { peers += it }

    suspend fun currentGoal(): ChatGoal = checkNotNull(goals.get(sessionId)) { "goal missing for $sessionId" }

    suspend fun history(): ChatHistoryView = checkNotNull(ports.history.snapshot(sessionId)) { "history missing for $sessionId" }

    fun turns(): List<S323DeviceTurn> = chat.query(
        """SELECT task_id,generation,terminal,wake,session_id,goal_id FROM __android_chat_goal_turns
           WHERE session_id=? ORDER BY started_at_ms,revision,task_id""",
        sessionArg,
    ) {
        S323DeviceTurn(RuntimeTaskGeneration(TaskId.parse(it.text(0)), it.long(1)), it.long(2), it.long(3), it.text(4), it.text(5))
    }

    suspend fun heldTurn(text: String): S323DeviceTurn = withTimeout(S323_DEVICE_TIMEOUT) {
        while (chat.query(
                """SELECT COUNT(*) FROM chat_v2_blocks b JOIN chat_v2_messages m ON m.id=b.message_id
                   WHERE m.session_id=? AND m.role='assistant' AND b.content=? AND b.deleted_at IS NULL""",
                sessionArg + SqlValue.Text(text),
            ) { it.long(0) }.single() == 0L
        ) {
            delay(15)
        }
        turns().single().also {
            assertEquals(0L, it.terminal)
            assertEquals(1L, it.wake)
            assertEquals(RuntimeState.RUNNING, runtime.controller.snapshot(it.owner.taskId)?.state)
        }
    }

    suspend fun updateTicket(goal: ChatGoal, count: Int, wake: Boolean): CapabilityTicket {
        val turn = withTimeout(S323_DEVICE_TIMEOUT) {
            var rows = turns()
            while (rows.size < count) {
                val status = currentGoal().status
                check(status == ChatGoalStatus.ACTIVE || (!wake && status == ChatGoalStatus.WAITING_USER)) {
                    "unexpected goal status ${status.wire} before turn $count for $sessionId"
                }
                delay(15)
                rows = turns()
            }
            assertEquals("turn count at approval for $sessionId", count, rows.size)
            rows.last()
        }
        val ticket = awaitToolTicket(runtime, turn.owner.taskId)
        assertEquals(goal.goalId, turn.goalId)
        assertEquals(sessionId, turn.sessionId)
        assertEquals(0L, turn.terminal)
        assertEquals(if (wake) 1L else 0L, turn.wake)
        val snapshot = checkNotNull(runtime.controller.snapshot(turn.owner.taskId))
        assertEquals(RuntimeState.WAITING_APPROVAL, snapshot.state)
        assertEquals(turn.owner.generation, snapshot.ownership.generation)
        assertEquals(turn.owner, ticket.address.task)
        assertEquals("APP", ticket.binding.target.value)
        assertEquals(Process.myUid(), ticket.binding.uid)
        assertTrue(ticket.binding.caller.value.startsWith("caller.chat."))
        assertTrue(ticket.operation.value.startsWith("tools.invoke."))
        assertEquals("tool goal_update for APP", ticket.reviewText)
        assertEquals(ChatGoalStatus.ACTIVE, currentGoal().status)
        return ticket
    }

    suspend fun approve(ticket: CapabilityTicket) {
        assertTrue("approval not accepted for ${ticket.address.task}", runtime.capabilities.decide(ticket.address, allow = true))
    }

    suspend fun settled(status: ChatGoalStatus, requests: (() -> Int)? = null): ChatGoal {
        val stopped = withTimeout(S323_DEVICE_TIMEOUT) {
            goals.observe(sessionId).filterNotNull().first { it.status != ChatGoalStatus.ACTIVE }
        }
        val stage = "session=$sessionId goal=${stopped.goalId} status=${stopped.status.wire} " +
            "wakes=${stopped.accounting.continuationCount} tokens=${stopped.accounting.tokensUsed}" +
            (requests?.let { " requests=${it()}" } ?: "")
        Log.i("S323GoalDevice", "stage=goal-stop-observed $stage")
        assertEquals(stage, status, stopped.status)
        return stopped
    }

    suspend fun assertTerminalTurns(goal: ChatGoal, expected: List<S323DeviceOutcome>): List<S323DeviceTurn> {
        val observed = turns()
        assertEquals("admitted task count for $sessionId", expected.size, observed.size)
        assertEquals(observed.size, observed.map { it.owner.taskId }.toSet().size)
        for ((turn, outcome) in observed.zip(expected)) {
            assertEquals(sessionId, turn.sessionId)
            assertEquals(goal.goalId, turn.goalId)
            assertEquals(if (outcome.wake) 1L else 0L, turn.wake)
            assertTerminal(turn, outcome.state)
        }
        val terminal = turns()
        assertEquals(observed.map { it.copy(terminal = 1L) }, terminal)
        val actualTasks = runtimeTasks()
        assertEquals("runtime ledger tasks for $sessionId", terminal.map { it.owner }.toSet(), actualTasks.toSet())
        assertTrue(runtime.capabilities.pending().first().none { it.address.task in actualTasks })
        return terminal
    }

    private suspend fun assertTerminal(turn: S323DeviceTurn, state: RuntimeState) {
        val owner = turn.owner
        val finalized = awaitTerminal(runtime, owner.taskId)
        assertEquals(owner.generation, finalized.ownership.generation)
        assertEquals(state, finalized.state)
        assertNull(finalized.ownership.ownerId)
        val terminalEvents = runtime.controller.events(owner.taskId).filter {
            it.state.terminal && (it.type == RuntimeEventType.STATE_CHANGED || it.type == RuntimeEventType.RECONCILED)
        }
        assertEquals("terminal event count for $owner", 1, terminalEvents.size)
        assertEquals(owner.generation, terminalEvents.single().generation)
        assertEquals(state, terminalEvents.single().state)
    }

    fun assertUsage(turns: List<S323DeviceTurn>, vararg totals: Long) {
        assertEquals(turns.size, totals.size)
        val receipts = storage.chatUsageDatabase().query(
            "SELECT run_id,total_tokens,status FROM llm_usage_logs WHERE session_id=?",
            sessionArg,
        ) { Triple(it.text(0), it.long(1), it.text(2)) }
        val expected = turns.zip(totals.toList()).map { (turn, total) -> Triple(turn.owner.taskId.value, total, "success") }
        assertEquals(expected.sortedBy { it.first }, receipts.sortedBy { it.first })
    }

    suspend fun assertReopened(goal: ChatGoal, assistant: List<String>, hidden: List<String>) {
        val path = storage.activeRoot.resolve("databases/chat_v2.db")
        DatabaseRegistry.openShared(path, SharedDatabase.CHAT_V2, BundledMigrationSource(app)).use { reopened ->
            assertEquals(goal, com.deepstudent.features.chat.data.goal.SqlChatGoalStore { reopened }.get(sessionId))
            val readback = checkNotNull(com.deepstudent.features.chat.data.SqlChatRepository(reopened).load(sessionId))
            readback.assertS323Content(listOf(S323_DEVICE_SEED), assistant)
            readback.assertS323PrivateGoalDataAbsent(hidden)
        }
    }

    private fun runtimeTasks(): List<RuntimeTaskGeneration> = DatabaseRegistry.openLocal(
        storage.activeRoot.resolve("databases/runtime.db"),
    ).use { db ->
        db.query(
            "SELECT task_id,generation FROM runtime_tasks WHERE kind=? AND instr(dedupe_key,?)=1",
            listOf(SqlValue.Text(ChatGenerationTask.KIND.value), SqlValue.Text("$sessionId:")),
        ) { RuntimeTaskGeneration(TaskId.parse(it.text(0)), it.long(1)) }
    }

    suspend fun close() {
        var failure = runCatching {
            for (owner in runtimeTasks()) {
                if (runtime.controller.snapshot(owner.taskId)?.state?.terminal != true) {
                    ports.generation.cancel(owner.taskId)
                    awaitTerminal(runtime, owner.taskId)
                }
            }
        }.exceptionOrNull()
        peers.asReversed().forEach { peer ->
            runCatching { peer.close() }.onFailure { thrown ->
                val previous = failure
                if (previous == null) failure = thrown else previous.addSuppressed(thrown)
            }
        }
        failure?.let { throw it }
    }
}

internal data class S323DeviceTurn(
    val owner: RuntimeTaskGeneration,
    val terminal: Long,
    val wake: Long,
    val sessionId: String,
    val goalId: String,
)

internal data class S323DeviceOutcome(val state: RuntimeState = RuntimeState.COMPLETED, val wake: Boolean = true)

internal fun ChatConversation.assertS323Content(users: List<String>, assistants: List<String>) {
    assertEquals("user message count for ${session.id}", users.size, messages.count { it.role == "user" })
    assertTrue("persisted user content differs for ${session.id}", s323Contents("user") == users)
    assertTrue("persisted assistant content differs for ${session.id}", s323Contents("assistant") == assistants)
}

private fun ChatConversation.s323Contents(role: String) = messages.filter { it.role == role }.flatMap { message ->
    blocks.filter { it.messageId == message.id && it.type == "content" }.mapNotNull { it.details.content }
}

internal fun ChatConversation.assertS323PrivateGoalDataAbsent(hidden: List<String>) {
    val privateMarkers = hidden + LOCAL_GOAL_TOOLS
    assertFalse(
        "private tool block persisted for ${session.id}",
        blocks.any {
            it.type == "mcp_tool" || it.details.toolName != null || it.details.toolInput != null ||
                it.details.toolOutput != null || it.storage.toolCallId != null
        },
    )
    val stored = blocks.flatMap {
        listOfNotNull(it.details.content, it.details.error, it.details.citations?.literal(), it.storage.llmContent, it.storage.roundText)
    }
    val replay = messages.flatMap {
        listOfNotNull(it.replayMetadata(), it.payload.metadata, it.payload.sharedContext) + it.variantItems().orEmpty().mapNotNull { v ->
            v.metadata
        }
    }.map { it.literal() }
    assertFalse("private goal data persisted for ${session.id}", (stored + replay).any { field -> privateMarkers.any(field::contains) })
}

internal const val S323_DEVICE_SEED = "synthetic tablet user seed"
internal const val S323_DEVICE_TIMEOUT = 20_000L
