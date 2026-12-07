package com.deepstudent.app.runtime

import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.features.notes.data.NoteResourceInput
import com.deepstudent.features.notes.data.NoteResourceWriter
import com.deepstudent.features.notes.data.SqlNoteRepository
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ModelFeatures
import com.deepstudent.services.providers.api.ModelParameters
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ModelRuntime
import com.deepstudent.services.providers.api.ProviderAdapterLocator
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderCancellation
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderCredentialStore
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderProtocolSource
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamResult
import com.deepstudent.services.providers.api.ProviderTool
import com.deepstudent.services.providers.api.ResolvedProviderConfig
import com.deepstudent.services.providers.api.VendorConfig
import com.deepstudent.services.providers.api.VendorConnection
import com.deepstudent.services.providers.api.VendorIdentity
import com.deepstudent.services.providers.api.VendorProtocolDefaults
import com.deepstudent.services.resources.api.InlineNoteResource
import com.deepstudent.services.resources.data.SqlInlineResourceWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class MainChatCompactionServiceTest {
    private val root = Files.createTempDirectory("s324-chat-compaction-service").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val sessionId = "sess_s324_service"

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun compactionKeepsWholeTurnTailPersistsRealSummaryAndFlushesAsynchronously() = runBlocking {
        withDatabases { chat, memory ->
            seed(chat, turns = 8, bodyCodePoints = 80)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val extractionStarted = CompletableDeferred<Unit>()
            val finishExtraction = CompletableDeferred<Unit>()
            val provider = ScriptedProvider { index, messages, _ ->
                when (index) {
                    0 -> success("真实摘要：用户目标和关键决定已保留。")

                    1 -> {
                        assertTrue(messages.last().text.contains("turn-0-user"))
                        extractionStarted.complete(Unit)
                        finishExtraction.await()
                        success("""{"facts":[{"title":"语言偏好","content":"用户偏好中文"}],"activities":[]}""")
                    }

                    else -> error("unexpected provider call $index")
                }
            }
            val service = service(chat, memory, provider, scope)
            try {
                assertTrue(service.compact(sessionId, selection(), automatic = false, countTokens = ::countTokens))
                withTimeout(5_000) { extractionStarted.await() }

                val captured = SqlChatContextHistoryReader { chat }.capture(sessionId)!!
                val compaction = captured.compaction
                assertNotNull(compaction)
                assertEquals("msg_turn-6-user", compaction?.tailStartMessageId)
                val summary = captured.turn.conversation.blocks.single { it.type == "compaction_summary" }
                assertEquals("真实摘要：用户目标和关键决定已保留。", summary.details.content)
                assertEquals(
                    16L,
                    chat.query(
                        "SELECT COUNT(*) FROM chat_v2_messages WHERE session_id=? AND deleted_at IS NULL AND id LIKE 'msg_turn-%'",
                        listOf(text(sessionId)),
                    ) { it.long(0) }.single(),
                )
                val flush = chat.query(
                    "SELECT status,segment_text FROM chat_v2_compaction_memory_flushes WHERE session_id=?",
                    listOf(text(sessionId)),
                ) { it.text(0) to it.text(1) }.single()
                assertEquals("processing", flush.first)
                assertTrue(flush.second.contains("turn-0-user"))
                assertTrue(flush.second.contains("turn-5-assistant"))
                assertFalse(flush.second.contains("turn-6-user"))

                finishExtraction.complete(Unit)
                awaitFlushComplete(chat)
                val recalled = memory.searchMemory("中文", 3)
                assertEquals(1, recalled.size)
                assertEquals("用户偏好中文", recalled.single().content)
            } finally {
                finishExtraction.complete(Unit)
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    @Test fun manualFailureCancellationAndOCCKeepThePreviousActiveSummary() = runBlocking {
        withDatabases { chat, memory ->
            seed(chat, turns = 8, bodyCodePoints = 80)
            memory.setMemoryPrivacyMode(true)
            var response: suspend (List<ProviderMessage>) -> ProviderResult<ProviderStreamResult> = { success("初始摘要") }
            val enteredOcc = CompletableDeferred<Unit>()
            val finishOcc = CompletableDeferred<Unit>()
            var waitForOcc = false
            val provider = ScriptedProvider { _, messages, _ ->
                if (waitForOcc) {
                    enteredOcc.complete(Unit)
                    finishOcc.await()
                }
                response(messages)
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val service = service(chat, memory, provider, scope)
            try {
                assertTrue(service.compact(sessionId, selection(), automatic = false, countTokens = ::countTokens))
                val original = activeCompactionId(chat)

                response = { ProviderResult.Failure(ProviderFailure(ProviderFailureCode.NETWORK)) }
                assertFalse(service.compact(sessionId, selection(), automatic = false, countTokens = ::countTokens))
                assertEquals(original, activeCompactionId(chat))

                response = { ProviderResult.Cancelled }
                try {
                    service.compact(sessionId, selection(), automatic = false, countTokens = ::countTokens)
                    throw AssertionError("cancelled summary unexpectedly committed")
                } catch (_: kotlinx.coroutines.CancellationException) {
                    assertEquals(original, activeCompactionId(chat))
                }

                waitForOcc = true
                response = { success("并发冲突摘要") }
                val pending = async {
                    service.compact(sessionId, selection(), automatic = false, countTokens = ::countTokens)
                }
                withTimeout(5_000) { enteredOcc.await() }
                chat.execute(
                    "INSERT INTO chat_v2_messages(id,session_id,role,block_ids_json,timestamp) VALUES(?,?, 'assistant','[]',?)",
                    listOf(text("msg_concurrent_append"), text(sessionId), SqlValue.Integer(99_999L)),
                )
                finishOcc.complete(Unit)
                assertFalse(pending.await())
                assertEquals(original, activeCompactionId(chat))
                assertEquals("初始摘要", activeSummary(chat, original))
            } finally {
                finishOcc.complete(Unit)
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    @Test fun automaticProviderFailureCommitsBoundedStaticFallbackWithoutReplacingRawHistory() = runBlocking {
        withDatabases { chat, memory ->
            seed(chat, turns = 12, bodyCodePoints = 500)
            memory.setMemoryPrivacyMode(true)
            val provider = ScriptedProvider { _, _, _ -> ProviderResult.Failure(ProviderFailure(ProviderFailureCode.NETWORK)) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val service = service(chat, memory, provider, scope)
            try {
                assertTrue(
                    service.compact(
                        sessionId,
                        selection(contextWindow = 5_000, outputTokens = 256),
                        automatic = true,
                        countTokens = ::countTokens,
                    ),
                )
                val active = activeCompactionId(chat)
                val summary = activeSummary(chat, active)
                assertTrue(summary.contains("静态降级摘要"))
                assertEquals(
                    12L * 2,
                    chat.query(
                        "SELECT COUNT(*) FROM chat_v2_messages WHERE session_id=? AND id LIKE 'msg_turn-%' AND deleted_at IS NULL",
                        listOf(text(sessionId)),
                    ) { it.long(0) }.single(),
                )
                val metadata = JsonValue.parseObject(
                    chat.query(
                        "SELECT tool_output_json FROM chat_v2_blocks WHERE block_type='compaction_summary'",
                    ) { it.text(0) }.single(),
                )
                assertEquals(JsonValue.bool(true), metadata["summaryDegraded"])
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    private suspend fun withDatabases(block: suspend (SqlDatabase, SqlNoteRepository) -> Unit) {
        DatabaseFactory.openShared(root.resolve("chat.db"), SharedDatabase.CHAT_V2, migrations).use { chat ->
            DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, migrations).use { vfs ->
                block(chat, SqlNoteRepository(vfs, inlineWriter(), SystemWallClock))
            }
        }
    }

    private fun service(chat: SqlDatabase, memory: SqlNoteRepository, providers: ProviderConfigService, scope: CoroutineScope) =
        MainChatCompactionService(
            SqlChatContextHistoryReader { chat },
            { chat },
            providers,
            ProviderCallAccess(
                ProviderCredentialStore { error("fake provider must not read credentials") },
                ProviderAdapterLocator { null },
            ),
            memory,
            scope,
            NoopLogger,
        )

    private suspend fun seed(chat: SqlDatabase, turns: Int, bodyCodePoints: Int) {
        val messages = mutableListOf<ChatMessage>()
        val blocks = mutableListOf<ChatBlock>()
        for (turn in 0 until turns) {
            val userId = "msg_turn-$turn-user"
            val assistantId = "msg_turn-$turn-assistant"
            val body = "turn-$turn-user " + "U".repeat(bodyCodePoints)
            messages += ChatMessage(userId, sessionId, "user", listOf("blk_$userId"), turn * 2L + 1)
            messages += ChatMessage(assistantId, sessionId, "assistant", listOf("blk_$assistantId"), turn * 2L + 2)
            blocks += ChatBlock("blk_$userId", userId, "content", "success", 0, BlockDetails(content = body))
            blocks += ChatBlock(
                "blk_$assistantId",
                assistantId,
                "content",
                "success",
                0,
                BlockDetails(content = "turn-$turn-assistant " + "A".repeat(bodyCodePoints)),
            )
        }
        val now = Instant.parse("2026-12-07T00:00:00Z").toString()
        SqlChatRepository(chat).save(ChatConversation(ChatSession(sessionId, "chat", now, now), messages, blocks))
    }

    private fun inlineWriter() = NoteResourceWriter { tx, input: NoteResourceInput ->
        SqlInlineResourceWriter().put(
            tx,
            InlineNoteResource(ResourceId.parse(input.resourceId), input.noteId, input.content, input.nowMillis),
        ).value
    }

    private fun selection(contextWindow: Int = 32_768, outputTokens: Int = 512): ProviderSelection {
        val vendor = VendorConfig(
            VendorIdentity("s324-fixture", "custom"),
            VendorConnection("https://s324.invalid/v1", AuthMode.NONE),
            VendorProtocolDefaults(ProviderProtocol.OPENAI_CHAT_COMPLETIONS),
        )
        val profile = ModelProfile(
            "cfg-s324",
            vendor.id,
            "offline-test-model",
            protocol = ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
        )
        return ProviderSelection(
            vendor,
            profile,
            ModelRuntime(
                capabilities = ModelCapabilities(text = true, streaming = true),
                features = ModelFeatures(),
                parameters = ModelParameters(maxOutputTokens = outputTokens),
                contextWindow = contextWindow,
            ),
            ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
        )
    }

    private suspend fun countTokens(text: String): Int = (text.codePointCount(0, text.length) + 3) / 4

    private suspend fun awaitFlushComplete(chat: SqlDatabase) = withTimeout(5_000) {
        while (chat.query(
                "SELECT status FROM chat_v2_compaction_memory_flushes WHERE session_id=?",
                listOf(text(sessionId)),
            ) { it.text(0) }.singleOrNull() != "completed"
        ) {
            delay(10)
        }
    }

    private fun activeCompactionId(chat: SqlDatabase): String = chat.query(
        "SELECT last_compaction_id FROM chat_v2_sessions WHERE id=?",
        listOf(text(sessionId)),
    ) { it.text(0) }.single()

    private fun activeSummary(chat: SqlDatabase, compactionId: String): String = chat.query(
        "SELECT b.content FROM chat_v2_blocks b JOIN chat_v2_compactions c ON c.summary_message_id=b.message_id WHERE c.id=?",
        listOf(text(compactionId)),
    ) { it.text(0) }.single()

    private fun text(value: String) = SqlValue.Text(value)

    private class ScriptedProvider(
        private val answer: suspend (Int, List<ProviderMessage>, ProviderCancellation) -> ProviderResult<ProviderStreamResult>,
    ) : ProviderConfigService {
        private val calls = AtomicInteger()
        override fun resolve(selection: ProviderSelection): ProviderResult<ResolvedProviderConfig> =
            ProviderResult.Failure(ProviderFailure(ProviderFailureCode.INVALID_ENDPOINT))

        override suspend fun call(
            selection: ProviderSelection,
            messages: List<ProviderMessage>,
            tools: List<ProviderTool>,
            sessionId: String?,
            cancellation: ProviderCancellation,
            access: ProviderCallAccess,
            events: ProviderEventSink,
        ): ProviderResult<ProviderStreamResult> = answer(calls.getAndIncrement(), messages, cancellation)
    }

    private fun success(text: String) = ProviderResult.Success(
        ProviderStreamResult(text, stopReason = ProviderStopReason.STOP),
    )
}
