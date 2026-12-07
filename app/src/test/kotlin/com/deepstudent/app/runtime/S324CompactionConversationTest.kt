package com.deepstudent.app.runtime

import com.deepstudent.app.runtime.goal.S323GoalFixture
import com.deepstudent.app.runtime.goal.S323_SESSION
import com.deepstudent.app.runtime.goal.s323Model
import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatCompactionCommit
import com.deepstudent.features.chat.api.ChatCompactionRange
import com.deepstudent.features.chat.api.ChatCompactionSummary
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.data.SqlChatCompactionStore
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatConversationMutations
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.features.notes.api.WriteMemory
import com.deepstudent.features.notes.data.NoteResourceWriter
import com.deepstudent.features.notes.data.SqlNoteRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.providers.api.ProviderRawConfig
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory
import com.deepstudent.services.providers.backend.ProviderRawConfigDecoder
import com.deepstudent.services.providers.backend.TiktokenTokenizer
import com.deepstudent.services.resources.api.InlineNoteResource
import com.deepstudent.services.resources.data.SqlInlineResourceWriter
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class S324CompactionConversationTest {
    private val root = Files.createTempDirectory("s324-compaction-conversation").toFile()
    private val model = s323Model().let {
        ChatGenerationModel(
            it.modelId,
            it.configId,
            it.route,
            confirmation = ChatModelConfirmation("https://s323.example.test/v1", it.modelId, 8_192, inputLimit = INPUT_LIMIT),
        )
    }

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun sendContinuesAfterItsOwnCompactionAndReopensTheSameHistory(): Unit = runBlocking {
        lateinit var active: Summary
        lateinit var originalIds: List<String>
        lateinit var firstSendIds: List<String>
        withS324Notes(root) { memory ->
            memory.setMemoryAutoExtractEnabled(false)
            withS323GoalRuntime(
                root,
                listOf(s323Text(SUMMARY), s323Text(FIRST_REPLY)),
                memoryNotes = memory,
                enableCompaction = true,
                seedIfEmpty = false,
            ) { fixture, peers ->
                originalIds = seedLongHistory(fixture.chat)
                val task = fixture.submit("s324-overflow", "continue first")
                active = fixture.chat.summary()
                assertEquals(SUMMARY, active.text)
                assertTrue(peers[0].captured().body.contains("conversation_range"))
                val state = checkNotNull(fixture.controller.snapshot(task))
                assertEquals(
                    "after summary commit: ${fixture.generationFailureCode ?: state.execution.error?.code}, " +
                        "provider requests=${fixture.network.requests}, completed replies=${fixture.chat.replyStatuses(FIRST_REPLY).size}",
                    RuntimeState.COMPLETED,
                    state.state,
                )
                assertEquals(2, fixture.network.requests)
                assertSummaryAndTail(peers[1].captured().body, active)
                assertReply(fixture.chat, FIRST_REPLY)
                firstSendIds = assertRawRows(fixture.chat, originalIds, 2)
            }
        }
        withS324Notes(root) { memory ->
            withS323GoalRuntime(
                root,
                listOf(s323Text(SECOND_REPLY)),
                memoryNotes = memory,
                enableCompaction = true,
                seedIfEmpty = false,
            ) { fixture, peers ->
                assertEquals(active, fixture.chat.summary())
                assertEquals(firstSendIds, fixture.chat.rawIds())
                val task = fixture.submit("s324-reopen", "continue again")
                assertEquals(RuntimeState.COMPLETED, fixture.controller.snapshot(task)?.state)
                assertEquals(1, fixture.network.requests)
                assertEquals(active, fixture.chat.summary())
                val sent = peers.single().captured().body
                assertSummaryAndTail(sent, active)
                assertTrue(sent.contains(FIRST_REPLY))
                assertReply(fixture.chat, SECOND_REPLY)
                assertRawRows(fixture.chat, firstSendIds, 2)
                assertRawRows(fixture.chat, originalIds, 4)
            }
        }
    }

    @Test fun editToAnOriginalBlockDuringSummaryKeepsThePreviousCompaction(): Unit = runBlocking {
        lateinit var originalRevision: String
        withS324Notes(root) { memory ->
            memory.setMemoryAutoExtractEnabled(true)
            withS323GoalRuntime(
                root,
                listOf(s323Text("stale summary")),
                memoryNotes = memory,
                enableCompaction = true,
                seedIfEmpty = false,
                beforeProviderResponse = {
                    DatabaseFactory.openShared(root.resolve("chat.db"), SharedDatabase.CHAT_V2, s324Migrations()).use { writer ->
                        val history = SqlChatConversationMutations({ writer }).snapshot(S323_SESSION)
                        check(history?.revision == originalRevision)
                        writer.execute(
                            "UPDATE chat_v2_blocks SET content=? WHERE id=?",
                            listOf(SqlValue.Text("concurrently edited block"), SqlValue.Text("blk_${marker(1, "user")}")),
                        )
                    }
                },
            ) { fixture, peers ->
                val chat = fixture.chat
                val ids = seedLongHistory(chat)
                val prior = ChatCompactionCommit(
                    sessionId = S323_SESSION,
                    range = ChatCompactionRange(null, ids, ids.first(), ids[2]),
                    summary = ChatCompactionSummary(SUMMARY, "manual", false, false, model.modelId, model.configId),
                    createdAtMillis = 30L,
                    memoryFlushSegments = emptyList(),
                )
                assertTrue(SqlChatCompactionStore { chat }.commit(prior))
                val active = chat.summary()
                originalRevision = checkNotNull(fixture.ports.history.snapshot(S323_SESSION)).revision
                val task = fixture.submit("s324-conflict", "continue after external edit")
                assertEquals(RuntimeState.FAILED, fixture.controller.snapshot(task)?.state)
                assertEquals(1, fixture.network.requests)
                assertTrue(peers.single().captured().body.contains(marker(1, "user")))
                assertEquals(active, chat.summary())
                assertEquals(ids, chat.rawIds())
                assertEquals(0L, chat.flushCount())
                assertEquals(
                    "concurrently edited block",
                    chat.query(
                        "SELECT content FROM chat_v2_blocks WHERE id=?",
                        listOf(SqlValue.Text("blk_${marker(1, "user")}")),
                    ) { it.text(0) }.single(),
                )
            }
        }
    }

    @Test fun sessionWithMemoryDisabledCompactsWithoutRecallingOrQueueingMemory(): Unit = runBlocking {
        val query = "needle-orchid"
        val memoryContent = "distinctive remembered preference orchid"
        withS324Notes(root) { memory ->
            memory.setMemoryAutoExtractEnabled(true)
            val note = memory.writeMemory(WriteMemory("s324-memory-disabled", query, memoryContent))
            assertEquals(note.id, memory.searchMemory(query).single().id)
            withS323GoalRuntime(
                root,
                listOf(s323Text(SUMMARY), s323Text(FIRST_REPLY)),
                memoryNotes = memory,
                enableCompaction = true,
                seedIfEmpty = false,
            ) { fixture, peers ->
                val chat = fixture.chat
                val ids = seedLongHistory(chat)
                chat.execute(
                    "INSERT INTO chat_v2_session_state(session_id,updated_at,memory_enabled) VALUES(?, ?, 0)",
                    listOf(SqlValue.Text(S323_SESSION), SqlValue.Text("2026-12-03T00:00:00Z")),
                )
                val task = fixture.submit("s324-memory-disabled", query)
                val active = chat.summary()
                assertEquals(SUMMARY, active.text)
                assertEquals(0L, chat.flushCount())
                assertEquals(RuntimeState.COMPLETED, fixture.controller.snapshot(task)?.state)
                assertEquals(2, fixture.network.requests)
                val sent = peers[1].captured().body
                assertSummaryAndTail(sent, active)
                assertFalse(sent.contains(memoryContent))
                assertFalse(sent.contains("<memory>"))
                assertFalse(sent.contains("builtin-memory_"))
                assertReply(chat, FIRST_REPLY)
                assertRawRows(chat, ids, 2)
            }
        }
    }

    private suspend fun S323GoalFixture.submit(id: String, content: String): TaskId {
        val revision = checkNotNull(ports.history.snapshot(S323_SESSION)).revision
        val task = ports.generation.submit(
            ChatGenerationRequest(id, S323_SESSION, revision, ChatGenerationIntent.Send(content), listOf(model)),
        )
        drain()
        return task.taskId
    }

    private suspend fun seedLongHistory(chat: SqlDatabase): List<String> {
        val messages = mutableListOf<ChatMessage>()
        val blocks = mutableListOf<ChatBlock>()
        for (turn in 0 until TURNS) {
            for ((offset, role) in listOf("user", "assistant").withIndex()) {
                val marker = marker(turn, role)
                val message = "msg_$marker"
                val block = "blk_$marker"
                messages += ChatMessage(message, S323_SESSION, role, listOf(block), turn * 2L + offset + 1)
                blocks += ChatBlock(block, message, "content", "success", 0, BlockDetails(content = marker + " relay".repeat(145)))
            }
        }
        val raw = ProviderRawConfig(model.route.literal())
        val selected = (ProviderRawConfigDecoder.decodeSelection(raw) as ProviderResult.Success).value
        val approved = MainChatModelPolicy(
            FrozenModelCapabilityDirectory(),
            TiktokenTokenizer(),
        ).requireModel(selected, model.confirmation, null)
        assertEquals(INPUT_LIMIT, approved.inputBudget)
        val historyTokens = blocks.sumOf { approved.counter.tokens(checkNotNull(it.details.content)) }
        assertTrue("raw history contains $historyTokens model tokens", historyTokens > INPUT_LIMIT)
        val at = "2026-12-03T00:00:00Z"
        SqlChatRepository(chat).save(ChatConversation(ChatSession(S323_SESSION, "chat", at, at), messages, blocks))
        return messages.map(ChatMessage::id)
    }

    private suspend fun SqlDatabase.summary(): Summary {
        val snapshot = checkNotNull(SqlChatContextHistoryReader { this }.capture(S323_SESSION))
        val active = checkNotNull(snapshot.compaction) { "summary was not committed" }
        assertEquals(1L, query("SELECT COUNT(*) FROM chat_v2_compactions") { it.long(0) }.single())
        val summaries = snapshot.turn.conversation.blocks.filter { it.type == "compaction_summary" }
        val text = checkNotNull(summaries.single().also { assertEquals(active.summaryMessageId, it.messageId) }.details.content)
        val tail = (1 until TURNS).single { active.tailStartMessageId == "msg_${marker(it, "user")}" }
        return Summary(active.id, text, tail)
    }

    private fun assertSummaryAndTail(body: String, summary: Summary) {
        assertTrue(body.contains(summary.text))
        val tail = (summary.tail until TURNS).flatMap { listOf(marker(it, "user"), marker(it, "assistant")) }
        val positions = tail.map { body.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted().distinct(), positions)
        for (turn in 0 until summary.tail) {
            assertFalse(body.contains(marker(turn, "user")))
            assertFalse(body.contains(marker(turn, "assistant")))
        }
    }

    private fun assertReply(chat: SqlDatabase, reply: String) {
        assertEquals(listOf("success"), chat.replyStatuses(reply))
    }

    private fun SqlDatabase.replyStatuses(reply: String) =
        query("SELECT status FROM chat_v2_blocks WHERE content=?", listOf(SqlValue.Text(reply))) { it.text(0) }

    private fun SqlDatabase.flushCount() = query("SELECT COUNT(*) FROM chat_v2_compaction_memory_flushes") { it.long(0) }.single()

    private fun assertRawRows(chat: SqlDatabase, before: List<String>, added: Int): List<String> {
        val after = chat.rawIds()
        assertTrue(after.containsAll(before))
        assertEquals(before.size + added, after.size)
        return after
    }

    private fun SqlDatabase.rawIds(): List<String> = query(
        """SELECT m.id FROM chat_v2_messages m
            WHERE m.deleted_at IS NULL AND NOT EXISTS (
                SELECT 1 FROM chat_v2_blocks b WHERE b.message_id=m.id AND b.block_type='compaction_summary'
            )
            ORDER BY m.timestamp,m.rowid
        """.trimIndent(),
    ) { it.text(0) }

    private data class Summary(val id: String, val text: String, val tail: Int)

    private companion object {
        const val TURNS = 14
        const val INPUT_LIMIT = 4_150
        const val SUMMARY = "stored compaction result"
        const val FIRST_REPLY = "first normal completion"
        const val SECOND_REPLY = "second normal completion"

        fun marker(turn: Int, role: String) = "s324-history-$turn-$role"
    }
}

internal fun s324Migrations(): MigrationSource {
    val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    return MigrationSource { project.resolve(it).readBytes() }
}

internal suspend fun <T> withS324Notes(root: File, run: suspend (SqlNoteRepository) -> T): T =
    withS324Vfs(root) { _, memory -> run(memory) }

internal suspend fun <T> withS324Vfs(
    root: File,
    clock: WallClock = SystemWallClock,
    run: suspend (SqlDatabase, SqlNoteRepository) -> T,
): T = DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, s324Migrations()).use { vfs ->
    val writer = NoteResourceWriter { tx, input ->
        SqlInlineResourceWriter().put(
            tx,
            InlineNoteResource(ResourceId.parse(input.resourceId), input.noteId, input.content, input.nowMillis),
        ).value
    }
    run(vfs, SqlNoteRepository(vfs, writer, clock))
}
