package com.deepstudent.app.runtime

import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.goal.s323DeviceModel
import com.deepstudent.app.runtime.goal.s323DeviceText
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.app.script.awaitTerminal
import com.deepstudent.app.script.awaitToolTicket
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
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
import com.deepstudent.features.chat.api.MemoryFlushSegment
import com.deepstudent.features.chat.data.SqlChatCompactionStore
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.features.notes.api.WriteMemory
import com.deepstudent.features.notes.data.NoteResourceWriter
import com.deepstudent.features.notes.data.SqlNoteRepository
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseRegistry
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderRawConfig
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.backend.ProviderRawConfigDecoder
import com.deepstudent.services.resources.api.InlineNoteResource
import com.deepstudent.services.resources.data.SqlInlineResourceWriter
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class S324TabletTest {
    @Test fun formalSendRecallsMemoryAndApprovesScopedWrite(): Unit = runBlocking {
        val app = tabletApp()
        val storage = app.storage()
        val session = "sess_s324_tablet_memory"
        storage.chatRepository.save(seed(session, 1))
        val notes = storage.memoryNotes
        val remembered = notes.writeMemory(WriteMemory("s324-tablet-seed", "<synthetic detail>", "琥珀练习 vivid drill"))
        val queue = AtomicInteger()
        peer {
            when (queue.getAndIncrement()) {
                0 -> writeToolReply()
                1 -> s323DeviceText("tablet approval completed")
                else -> MockResponse().setResponseCode(400)
            }
        }.use { server ->
            val task = app.submit(session, "琥珀练习", model(server))
            val runtime = app.runtime()
            val ticket = awaitToolTicket(runtime, task)
            assertEquals(Process.myUid(), ticket.binding.uid)
            assertEquals("memory.vfs", ticket.binding.resource.value)
            assertTrue(ticket.reviewText.orEmpty().contains("builtin-memory_write"))
            assertEquals(RuntimeState.WAITING_APPROVAL, runtime.controller.snapshot(task)?.state)
            val vfs = storage.databaseForSync()
            assertEquals(emptyList<String>(), vfs.receiptIds(WRITE_KEY))
            val initial = server.requestBody()
            assertTrue(initial.contains("<memory>"))
            assertTrue(initial.contains("&lt;synthetic detail&gt;"))
            assertTrue(initial.contains("vivid drill"))
            assertTrue(runtime.capabilities.decide(ticket.address, allow = true))
            app.assertState(task, RuntimeState.COMPLETED)
            assertEquals(2, server.requestCount)
            val noteId = vfs.receiptIds(WRITE_KEY).single()
            assertTrue(server.requestBody().contains(noteId))
            assertEquals(noteId, notes.searchMemory("saffron replay").single().id)
            assertEquals("saffron replay result", notes.readMemory(noteId)?.content)
            assertEquals(remembered.id, notes.searchMemory("琥珀练习").single().id)
            assertTrue(storage.chatRepository.load(session)?.blocks.orEmpty().any { it.details.content == "tablet approval completed" })
        }
    }

    @Test fun formalOverflowCompactsContinuesAndFlushesOnAndroid(): Unit = runBlocking {
        val app = tabletApp()
        val storage = app.storage()
        val chat = storage.chatDatabase()
        val original = seed(REOPEN, 14)
        assertNull(storage.chatRepository.load(REOPEN))
        storage.chatRepository.save(original)
        storage.memoryNotes.setMemoryAutoExtractEnabled(true)
        val extracts = AtomicInteger()
        val today = LocalDate.now()
        peer { req ->
            val text = req.body.clone().readUtf8()
            when {
                "<conversation_range>" in text -> s323DeviceText(SUMMARY)

                "从对话中安全提取用户记忆" in text -> {
                    val facts = if (extracts.getAndIncrement() == 0) """{"title":"Tablet fact","content":"amethyst recall"}""" else ""
                    s323DeviceText("""{"facts":[$facts],"activities":["$ACTIVITY","$ACTIVITY","$NEXT_ACTIVITY"]}""")
                }

                else -> s323DeviceText(FIRST_REPLY)
            }
        }.use { server ->
            app.assertState(app.submit(REOPEN, "continue on tablet", model(server, limited = true)), RuntimeState.COMPLETED)
            val snapshot = checkNotNull(storage.chatContextHistory.capture(REOPEN))
            val active = checkNotNull(snapshot.compaction)
            assertEquals(SUMMARY, snapshot.turn.conversation.blocks.single { it.messageId == active.summaryMessageId }.details.content)
            assertEquals(
                listOf(1L),
                chat.query(
                    "SELECT COUNT(*) FROM chat_v2_compactions WHERE id=? AND previous_compaction_id IS NULL",
                    listOf(text(active.id)),
                ) { it.long(0) },
            )
            assertEquals(original.messages.size + 2, snapshot.rawIds().size)
            assertTrue(snapshot.rawIds().containsAll(original.messages.map { it.id }))
            val flush = withTimeout(20_000L) {
                var rows = chat.flush(REOPEN)
                while (rows.isEmpty() || rows.any { it.status != "completed" }) {
                    delay(25)
                    rows = chat.flush(REOPEN)
                }
                rows
            }
            assertEquals(flush.indices.toList(), flush.map { it.ordinal })
            assertEquals(1L, flush.sumOf { it.facts })
            assertTrue(flush.all { it.activities == 3L && it.cleaned })
            assertEquals(flush.size, extracts.get())
            val requests = List(server.requestCount) { server.requestBody() }
            val summaries = requests.filter { "<conversation_range>" in it }
            val extraction = requests.filter { "从对话中安全提取用户记忆" in it }
            val normal = requests.single { it !in summaries && it !in extraction }
            assertTrue(summaries.isNotEmpty())
            assertEquals(summaries, requests.take(summaries.size))
            assertTrue(summaries.first().contains(original.messages.first().id))
            assertTrue(summaries.drop(1).all { "<previous_summary>" in it && SUMMARY in it })
            assertEquals(flush.size, extraction.size)
            assertEquals(summaries.size + extraction.size + 1, requests.size)
            Log.i("S324Tablet", "stage=request-roles summary=${summaries.size} extraction=${extraction.size} reply=1")
            assertProjection(normal, active.tailStartMessageId)
            assertEquals("amethyst recall", storage.memoryNotes.searchMemory("amethyst recall").single().content)
            val log = storage.memoryNotes.searchMemory(ACTIVITY).single()
            assertTrue(log.title in setOf("__daily_log_${today}__", "__daily_log_${LocalDate.now()}__"))
            assertEquals(listOf(ACTIVITY, NEXT_ACTIVITY), log.content.lines().map { it.substringAfter("] ") })
            assertTrue(log.content.lines().all { it.matches(Regex("- \\[\\d{2}:\\d{2}] .+")) })
            assertTrue(snapshot.turn.conversation.blocks.any { it.details.content == FIRST_REPLY })
            app.cacheDir.resolve(
                "s324-reopen-witness.txt",
            ).writeText(
                listOf(
                    Process.myPid().toString(),
                    active.id,
                    active.tailStartMessageId,
                    snapshot.rawIds().joinToString(","),
                ).joinToString("\n"),
            )
            Log.i("S324Tablet", "stage=before-reopen pid=${Process.myPid()} raw=${snapshot.rawIds().size} flush=${flush.size}")
        }
    }

    @Test fun newAppProcessReopensSameSummaryAndContinues(): Unit = runBlocking {
        val app = tabletApp()
        val (previousPid, previousId, tail, priorRaw) = app.cacheDir.resolve("s324-reopen-witness.txt").readLines()
        assertTrue("instrumentation must use a fresh application process", previousPid.toInt() != Process.myPid())
        val storage = app.storage()
        val before = checkNotNull(storage.chatContextHistory.capture(REOPEN))
        assertEquals(previousId, before.compaction?.id)
        assertEquals(tail, before.compaction?.tailStartMessageId)
        assertEquals(priorRaw.split(','), before.rawIds())
        assertEquals("amethyst recall", storage.memoryNotes.searchMemory("amethyst recall").single().content)
        peer { s323DeviceText("reply after real process reopen") }.use { server ->
            app.assertState(app.submit(REOPEN, "continue reopened", model(server, limited = true)), RuntimeState.COMPLETED)
            assertEquals(1, server.requestCount)
            val body = server.requestBody()
            assertProjection(body, tail)
            assertTrue(body.contains(FIRST_REPLY))
            val after = checkNotNull(storage.chatContextHistory.capture(REOPEN))
            assertEquals(previousId, after.compaction?.id)
            assertEquals(before.rawIds(), after.rawIds().take(before.rawIds().size))
            assertEquals(before.rawIds().size + 2, after.rawIds().size)
            assertTrue(after.turn.conversation.blocks.any { it.details.content == "reply after real process reopen" })
            Log.i("S324Tablet", "stage=after-reopen pid=${Process.myPid()} raw=${after.rawIds().size}")
        }
    }

    @Test fun concurrentEditKeepsTheOldActiveSummary(): Unit = runBlocking {
        val app = tabletApp()
        val storage = app.storage()
        val chat = storage.chatDatabase()
        val session = "sess_s324_tablet_conflict"
        val original = seed(session, 14)
        storage.chatRepository.save(original)
        assertTrue(SqlChatCompactionStore { chat }.commit(compaction(original)))
        val before = checkNotNull(storage.chatContextHistory.capture(session))
        val active = checkNotNull(before.compaction)
        val changed = original.blocks[2].id
        peer { req ->
            if ("<conversation_range>" !in req.body.clone().readUtf8()) return@peer MockResponse().setResponseCode(400)
            DatabaseRegistry.openShared(
                storage.activeRoot.resolve("databases/chat_v2.db"),
                SharedDatabase.CHAT_V2,
                BundledMigrationSource(app),
            ).use { writer ->
                writer.execute("UPDATE chat_v2_blocks SET content=? WHERE id=?", listOf(text(CONCURRENT_EDIT), text(changed)))
            }
            s323DeviceText("cannot replace the old summary")
        }.use { server ->
            app.assertState(app.submit(session, "concurrent device edit", model(server, limited = true)), RuntimeState.FAILED)
            assertEquals(1, server.requestCount)
            assertTrue(server.requestBody().contains("<conversation_range>"))
            val after = checkNotNull(storage.chatContextHistory.capture(session))
            assertEquals(active, after.compaction)
            assertEquals(before.rawIds(), after.rawIds())
            assertEquals(
                "previous tablet summary",
                after.turn.conversation.blocks.single {
                    it.messageId == active.summaryMessageId
                }.details.content,
            )
            assertEquals(CONCURRENT_EDIT, after.turn.conversation.blocks.single { it.id == changed }.details.content)
            assertTrue(chat.flush(session).isEmpty())
        }
    }

    @Test fun committedActivityIsNotDuplicatedWhenBothDatabaseFilesReopen(): Unit = runBlocking {
        val app = tabletApp()
        val dir = app.cacheDir.resolve("s324-recovery-${UUID.randomUUID()}")
        check(dir.mkdir())
        val session = "sess_s324_tablet_recovery"
        val segment = "seg_s324_tablet_recovery"
        val key = "compaction_flush:$segment:activity:0"
        val fact = "a durable tablet preference"
        val activity = "one committed tablet exercise"
        val original = seed(session, 2)
        try {
            val originalReceipts = withFiles(app, dir, "2026-12-06T21:34") { chat, vfs, notes ->
                SqlChatRepository(chat).save(original)
                val ledger = SqlChatCompactionStore { chat }
                assertTrue(
                    ledger.commit(
                        compaction(original, listOf(MemoryFlushSegment(segment, 0, "Synthetic frozen device transcript from two stores"))),
                    ),
                )
                val pending = checkNotNull(ledger.claimNext(session, "previous_worker", 1000L))
                assertEquals(segment, pending.segmentId)
                assertTrue(
                    ledger.saveExtraction(
                        segment,
                        "previous_worker",
                        """{"facts":[{"title":"tablet fact","content":"$fact"}],"activities":["$activity","$NEXT_ACTIVITY"]}""",
                        1001L,
                    ),
                )
                val note = notes.writeMemory(WriteMemory("compaction_flush:$segment:fact:0", "tablet fact", fact))
                assertTrue(ledger.updateProgress(segment, "previous_worker", 1, 0, 1002L))
                notes.appendMemoryActivity(key, activity)
                val day = notes.list(false).single { it.title.startsWith("__daily_log_") }
                assertEquals("- [21:34] $activity", day.content)
                assertEquals(0L, chat.flush(session).single().activities)
                assertEquals(listOf(day.id), vfs.receiptIds(key))
                listOf(note.id, day.id)
            }
            withFiles(app, dir, "2026-12-07T08:13") { chat, vfs, notes ->
                val ledger = SqlChatCompactionStore { chat }
                assertEquals("processing", chat.flush(session).single().status)
                peer { MockResponse().setResponseCode(400) }.use { server ->
                    val selected = ProviderRawConfigDecoder.decodeSelection(
                        ProviderRawConfig(model(server).route.literal()),
                        true,
                    ) as ProviderResult.Success
                    val access =
                        ProviderCallAccess({
                            error("saved extraction must not read credentials")
                        }, { error("saved extraction must not call a provider") })
                    val worker = MainMemoryFlushWorker(ledger, notes, ProviderConfigResolver(allowLoopback = true), access)
                    assertEquals(1, worker.drain(session, selected.value))
                    assertEquals(0, worker.drain(session, selected.value))
                    assertEquals(0, server.requestCount)
                }
                val log = notes.list(false).single { it.title == "__daily_log_2026-12-06__" }
                val nextDay = notes.list(false).single { it.title == "__daily_log_2026-12-07__" }
                assertEquals(originalReceipts, listOf(notes.searchMemory(fact).single().id, log.id))
                assertEquals("- [21:34] $activity", log.content)
                assertEquals("- [08:13] $NEXT_ACTIVITY", nextDay.content)
                assertEquals(listOf(log.id), vfs.receiptIds(key))
                assertEquals(listOf(nextDay.id), vfs.receiptIds("compaction_flush:$segment:activity:1"))
                assertEquals(listOf(Flush(0, "completed", 1, 2, true)), chat.flush(session))
            }
        } finally {
            check(dir.deleteRecursively())
        }
    }

    private suspend fun <T> withFiles(
        app: DstuApplication,
        dir: File,
        local: String,
        use: suspend (SqlDatabase, SqlDatabase, SqlNoteRepository) -> T,
    ): T {
        val migrations = BundledMigrationSource(app)
        val clock = WallClock { LocalDateTime.parse(local).atZone(ZoneId.systemDefault()).toInstant() }
        return DatabaseRegistry.openShared(dir.resolve("chat.db"), SharedDatabase.CHAT_V2, migrations).use { chat ->
            DatabaseRegistry.openShared(dir.resolve("vfs.db"), SharedDatabase.VFS, migrations).use { vfs ->
                val writer = NoteResourceWriter { tx, source ->
                    SqlInlineResourceWriter().put(
                        tx,
                        InlineNoteResource(ResourceId.parse(source.resourceId), source.noteId, source.content, source.nowMillis),
                    ).value
                }
                use(chat, vfs, SqlNoteRepository(vfs, writer, clock))
            }
        }
    }

    private fun tabletApp(): DstuApplication {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        assertEquals(context.applicationInfo.uid, Process.myUid())
        assertTrue(Process.myUid() >= 10_000)
        return DstuApplication.from(context)
    }

    private suspend fun DstuApplication.submit(session: String, input: String, model: ChatGenerationModel): TaskId {
        val ports = chatConversation()
        val revision = checkNotNull(ports.history.snapshot(session)).revision
        return ports.generation.submit(
            ChatGenerationRequest("s324-tablet-${UUID.randomUUID()}", session, revision, ChatGenerationIntent.Send(input), listOf(model)),
        ).taskId
    }

    private suspend fun DstuApplication.assertState(task: TaskId, expected: RuntimeState) {
        val status = awaitTerminal(runtime(), task)
        assertEquals("state for $task (${status.execution.error?.code})", expected, status.state)
    }

    private fun seed(session: String, turns: Int): ChatConversation {
        val messages = (0 until turns * 2).map { i ->
            val role = if (i % 2 == 0) "user" else "assistant"
            val id = "msg_${session}_${i}_$role"
            ChatMessage(id, session, role, listOf("blk_$id"), i + 1L)
        }
        val blocks = messages.map { message ->
            val marker = "s324-history-${message.id.substringAfterLast("${session}_")}"
            ChatBlock(
                message.blockIds.single(),
                message.id,
                "content",
                "success",
                0,
                BlockDetails(content = marker + if (turns == 14) " relay".repeat(145) else " synthetic fixture"),
            )
        }
        val at = "2026-12-03T00:00:00Z"
        return ChatConversation(ChatSession(session, "chat", at, at), messages, blocks)
    }

    private fun compaction(chat: ChatConversation, flush: List<MemoryFlushSegment> = emptyList()): ChatCompactionCommit {
        val ids = chat.messages.map(ChatMessage::id)
        return ChatCompactionCommit(
            chat.session.id,
            ChatCompactionRange(null, ids, ids.first(), ids[2]),
            ChatCompactionSummary("previous tablet summary", "manual", false, false, "gpt-5.6", "cfg_s323_device"),
            30L,
            flush,
        )
    }

    private fun com.deepstudent.features.chat.api.ChatContextHistory.rawIds(): List<String> {
        val summaryIds = turn.conversation.blocks.filter { it.type == "compaction_summary" }.map { it.messageId }.toSet()
        return turn.conversation.messages.map { it.id }.filterNot(summaryIds::contains)
    }

    private fun assertProjection(body: String, tail: String) {
        val marker = "s324-history-${tail.substringAfterLast("${REOPEN}_")}"
        assertTrue(body.contains(SUMMARY))
        assertTrue(body.contains(marker))
        assertFalse(body.contains("s324-history-0_user"))
    }

    private fun peer(reply: (RecordedRequest) -> MockResponse) = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = reply(request)
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
    }

    private fun model(peer: MockWebServer, limited: Boolean = false): ChatGenerationModel {
        val base = "http://127.0.0.1:${peer.port}/v1"
        val original = s323DeviceModel(base)
        return if (!limited) {
            original
        } else {
            ChatGenerationModel(
                original.modelId,
                original.configId,
                original.route,
                confirmation = ChatModelConfirmation(base, original.modelId, 8_192, inputLimit = 4_150),
            )
        }
    }

    private fun MockWebServer.requestBody(): String {
        val req = checkNotNull(takeRequest(1, TimeUnit.SECONDS))
        assertEquals("POST", req.method)
        assertEquals("/v1/chat/completions", req.path)
        assertNull(req.getHeader("Authorization"))
        assertNull(req.getHeader("X-API-Key"))
        return req.body.readUtf8()
    }

    private fun writeToolReply(): MockResponse {
        val args = JsonValue.text("""{"idempotencyKey":"$WRITE_KEY","title":"Tablet memory","content":"saffron replay result"}""").literal()
        return s318Sse(
            listOf(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_s324_tablet","type":"function","function":{"name":"builtin-memory_write","arguments":$args}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":8,"completion_tokens":2,"total_tokens":10}}""",
                "[DONE]",
            ),
        )
    }

    private fun text(value: String) = SqlValue.Text(value)

    private fun SqlDatabase.receiptIds(key: String) =
        query("SELECT note_id FROM memory_write_idempotency WHERE idempotency_key=?", listOf(text(key))) {
            it.text(0)
        }

    private fun SqlDatabase.flush(session: String) = query(
        """SELECT segment_ordinal,status,facts_completed,activities_completed,(segment_text='' AND extraction_json IS NULL)
           FROM chat_v2_compaction_memory_flushes WHERE session_id=? ORDER BY segment_ordinal""",
        listOf(text(session)),
    ) { Flush(it.long(0).toInt(), it.text(1), it.long(2), it.long(3), it.long(4) == 1L) }

    private data class Flush(val ordinal: Int, val status: String, val facts: Long, val activities: Long, val cleaned: Boolean)

    private companion object {
        const val REOPEN = "sess_s324_tablet_reopen"
        const val WRITE_KEY = "s324-tablet-broker-write"
        const val SUMMARY = "summarized tablet conversation"
        const val FIRST_REPLY = "first tablet continuation"
        const val ACTIVITY = "practiced violet rotations"
        const val NEXT_ACTIVITY = "checked ochre flashcards"
        const val CONCURRENT_EDIT = "concurrent tablet block edit"
    }
}
