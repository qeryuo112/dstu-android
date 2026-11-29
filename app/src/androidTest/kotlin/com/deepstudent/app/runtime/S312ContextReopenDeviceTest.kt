package com.deepstudent.app.runtime

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.features.chat.api.SessionDetails
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.features.chat.backend.application.LoadTurnSnapshot
import com.deepstudent.features.chat.backend.context.CompilerInputs
import com.deepstudent.features.chat.backend.context.ContextBudget
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.backend.context.ContextCompilerCompileOutcome
import com.deepstudent.features.chat.backend.context.ContextHistory
import com.deepstudent.features.chat.backend.context.ContextTurn
import com.deepstudent.features.chat.backend.context.FrozenPrompt
import com.deepstudent.features.chat.backend.context.ImageBudget
import com.deepstudent.features.chat.backend.context.MultimodalContentPart
import com.deepstudent.features.chat.backend.context.ToolPairBuilder
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/**
 * S3.12 设备验收（仅本单元，不动正式接线与 modules）：
 * 真实 cache dir + 真实 CHAT_V2 冻结迁移资产（BundledMigrationSource）打开共享库，
 * SqlChatRepository.save 入库，LoadTurnSnapshot 冻结后交给 ContextCompiler。覆盖：
 * 1) 入库→关→重开后持久历史可用：含真实 details 的 mcp_tool 块生成 call/result，
 *    身份只来自持久 details 与显式冻结 ReplayMeta（save 不写 sync/replay 列，
 *    测试不伪造任何生产所有者）；首次读回按业务字段校验（库投影的顺序与存储
 *    列由真实 DB 决定，不与输入全等比较），其后各次实际快照之间全等，编译不写回；
 * 2) 图片预算等值/少一/为 0：裁剪只发生在请求载荷，库里原资源不变；
 * 3) 错 session 快速失败与真实 Job 计数中途取消都不发布结果，原快照仍在；
 * 4) tokenBudget 边界：预算等于估算值→Ok，减一→ContextWindowExceeded 且不丢历史。
 * 夹具形状复用 ContextCompilerTest 的既有形状，不重新调研整个仓库。
 */
@RunWith(AndroidJUnit4::class)
class S312ContextReopenDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    private val reopenSession = "sess_s312_reopen"
    private val budgetSession = "sess_s312_budget"
    private val jobSession = "sess_s312_job"
    private val tokenSession = "sess_s312_token"

    @Before
    fun requireIsolatedTarget() {
        assertEquals(ISOLATED_APPLICATION_ID, instrumentation.targetContext.packageName)
    }

    /**
     * 用例一：入库→关→重开的持久历史（含可生成 call/result 的 tool block）。
     * 两次编译（跨一次额外关开）结果等值；编译后重开库，快照等值即未写回。
     */
    @Test
    fun persistedToolHistoryReopensDeterministicallyWithoutWriteBack(): Unit = runBlocking {
        val root = freshRoot("reopen")
        try {
            openChat(root).use { database ->
                Log.i(TAG, "open #1: save tool conversation into real chat_v2")
                SqlChatRepository(database).save(toolConversation(reopenSession))
            }
            Log.i(TAG, "closed; reopening chat_v2 for load")

            val snapshot1 = checkNotNull(loadSnapshot(root, reopenSession))
            // 首次读回按业务字段校验：block 顺序与 storage 由真实 DB 投影决定，不与输入全等比较。
            val loaded = snapshot1.conversation
            assertEquals(reopenSession, loaded.session.id)
            assertEquals("general_chat", loaded.session.mode)
            assertEquals("S3.12 reopen", loaded.session.details.title)
            assertEquals(false, loaded.session.details.titleLocked)
            assertEquals(listOf("m-s312-user", "m-s312-assist"), loaded.messages.map { it.id })
            assertEquals(listOf("user", "assistant"), loaded.messages.map { it.role })
            assertEquals("第一轮问题", loaded.blocks.first { it.messageId == "m-s312-user" }.details.content)
            val toolBlock = loaded.blocks.first { it.type == "mcp_tool" }
            assertEquals("m-s312-assist", toolBlock.messageId)
            assertEquals("lookup", toolBlock.details.toolName)
            assertEquals(JsonValue.parseObject("""{"q":"错题"}"""), toolBlock.details.toolInput)
            assertEquals(JsonValue.text("真实工具输出"), toolBlock.details.toolOutput)
            assertEquals(
                "查到了",
                loaded.blocks.first { it.type == "content" && it.messageId == "m-s312-assist" }.details.content,
            )
            assertNull(toolBlock.storage.toolCallId)
            assertNull(toolBlock.storage.roundText)

            val inputs = reopenInputs(reopenSession)
            val first = ContextCompiler().compile(snapshot1, inputs)
            Log.i(
                TAG,
                "compile #1 outcome=${first.outcome} historyRows=${first.diagnostics.historyRows} " +
                    "estimatedTokens=${first.diagnostics.estimatedTokens}",
            )
            assertEquals(ContextCompilerCompileOutcome.Ok, first.outcome)
            assertEquals(4, first.diagnostics.historyRows)
            assertEquals(listOf("第一轮问题", "工具回合", "真实工具输出", "查到了"), first.history.map { it.content })
            assertEquals(listOf("user", "assistant", "tool", "assistant"), first.history.map { it.role })
            val call = checkNotNull(first.history[1].toolCall)
            val result = checkNotNull(first.history[2].toolResult)
            assertEquals("call-s312-1", call.id)
            assertEquals(call.id, result.callId)
            assertEquals("lookup", call.toolName)
            assertEquals(JsonValue.parseObject("""{"q":"错题"}"""), call.argsJson)
            assertTrue(result.ok)
            assertEquals(JsonValue.text("真实工具输出"), result.dataJson)
            assertTrue(first.diagnostics.estimatedTokens > 0)
            assertTrue(first.tools.isEmpty())

            val snapshot2 = checkNotNull(loadSnapshot(root, reopenSession))
            assertEquals(snapshot1, snapshot2)
            assertEquals(first, ContextCompiler().compile(snapshot2, inputs))
            Log.i(TAG, "compile #2 after reopen equals compile #1")

            // 无显式 ReplayMeta 时，持久 details 单独也确定地生成 call/result（回退 ID），
            // 证明 call 身份并非来自伪造的生产所有者列。
            val snapshotPlain = checkNotNull(loadSnapshot(root, reopenSession))
            val plain = ContextCompiler().compile(snapshotPlain, inputs.copy(history = ContextHistory()))
            assertEquals("tc_b-s312-tool", plain.history[1].toolCall?.id)
            assertEquals("tc_b-s312-tool", plain.history[2].toolResult?.callId)

            // 编译之后再次重开：原库快照等值，编译未写回。
            assertEquals(snapshot1, checkNotNull(loadSnapshot(root, reopenSession)))
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * 用例二：预算等值（2 槽/预算 2）全保留、少一（预算 1）按确定性排序淘汰最旧、
     * imageBudget=0 全部不进载荷；被淘汰槽位只留占位说明，库里原资源始终不变。
     */
    @Test
    fun imageBudgetBoundsKeepOriginalPayloadUntouched(): Unit = runBlocking {
        val root = freshRoot("budget")
        try {
            openChat(root).use { database ->
                Log.i(TAG, "open #1: save image conversation into real chat_v2")
                SqlChatRepository(database).save(imageConversation(budgetSession))
            }
            val snapshot = checkNotNull(loadSnapshot(root, budgetSession))
            val originalPayloads = snapshot.conversation.messages.map { it.payload }

            for (budget in listOf(2, 1, 0)) {
                val inputs = budgetInputs(budget)
                val result = ContextCompiler().compile(snapshot, inputs)
                assertEquals(result, ContextCompiler().compile(snapshot, inputs))
                Log.i(
                    TAG,
                    "budget=$budget total=${result.diagnostics.imageSlotsTotal} " +
                        "selected=${result.diagnostics.imageSlotsSelected} trims=${result.trims.imageSources.size}",
                )
                assertEquals(2, result.diagnostics.imageSlotsTotal)
                assertEquals(minOf(budget, 2), result.diagnostics.imageSlotsSelected)
                assertEquals(2, result.diagnostics.historyRows)
                assertTrue(result.history.all { it.attachments.imageBase64 == null })
                assertTrue(
                    result.currentUserMessage.attachments.multimodalContent.orEmpty()
                        .none { it is MultimodalContentPart.ImageUrl },
                )
                // 内存快照与磁盘库中的原资源都不变。
                assertEquals(originalPayloads, snapshot.conversation.messages.map { it.payload })
                assertEquals(snapshot, checkNotNull(loadSnapshot(root, budgetSession)))
                when (budget) {
                    2 -> {
                        assertTrue(result.trims.imageSources.isEmpty())
                        assertEquals(
                            listOf("fixture-0"),
                            result.history[0].attachments.multimodalContent.orEmpty()
                                .filterIsInstance<MultimodalContentPart.ImageUrl>().map { it.base64 },
                        )
                        assertEquals(
                            listOf("fixture-1"),
                            result.history[1].attachments.multimodalContent.orEmpty()
                                .filterIsInstance<MultimodalContentPart.ImageUrl>().map { it.base64 },
                        )
                        assertTrue(
                            result.history.all { row ->
                                row.attachments.multimodalContent.orEmpty()
                                    .none { it is MultimodalContentPart.Text && it.text == ImageBudget.droppedImageNote(1) }
                            },
                        )
                    }

                    1 -> {
                        val trim = result.trims.imageSources.single()
                        assertEquals(0, trim.messageIndex)
                        assertEquals(0, trim.imageIndex)
                        assertEquals("ref-img-0", trim.imageId)
                        val older = result.history[0].attachments.multimodalContent.orEmpty()
                        assertTrue(older.none { it is MultimodalContentPart.ImageUrl })
                        assertEquals(ImageBudget.droppedImageNote(1), (older.last() as MultimodalContentPart.Text).text)
                        assertEquals(
                            listOf("fixture-1"),
                            result.history[1].attachments.multimodalContent.orEmpty()
                                .filterIsInstance<MultimodalContentPart.ImageUrl>().map { it.base64 },
                        )
                    }

                    else -> {
                        assertEquals(listOf(0, 1), result.trims.imageSources.map { it.messageIndex })
                        assertEquals(listOf("ref-img-0", "ref-img-1"), result.trims.imageSources.map { it.imageId })
                        for (row in result.history) {
                            val parts = row.attachments.multimodalContent.orEmpty()
                            assertTrue(parts.none { it is MultimodalContentPart.ImageUrl })
                            assertEquals(ImageBudget.droppedImageNote(1), (parts.last() as MultimodalContentPart.Text).text)
                        }
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * 用例二补充：tokenBudget 边界。预算等于估算值→Ok，减一→ContextWindowExceeded，
     * 且超预算只标记 outcome、不丢弃历史投影；编译后库中快照不变。
     */
    @Test
    fun tokenBudgetBoundaryClassifiesOkAndExceeded(): Unit = runBlocking {
        val root = freshRoot("token")
        try {
            openChat(root).use { database ->
                Log.i(TAG, "open #1: save plain conversation for token budget boundary")
                SqlChatRepository(database).save(plainConversation(tokenSession))
            }
            val snapshot = checkNotNull(loadSnapshot(root, tokenSession))
            val inputs = tokenInputs(tokenSession)
            val baseline = ContextCompiler().compile(snapshot, inputs)
            val estimated = baseline.diagnostics.estimatedTokens
            assertTrue("estimated tokens must be positive", estimated > 0)
            assertEquals(ContextCompilerCompileOutcome.Ok, baseline.outcome)

            val atBoundary = ContextCompiler().compile(
                snapshot,
                inputs.copy(budget = ContextBudget(tokenBudget = estimated)),
            )
            assertEquals(ContextCompilerCompileOutcome.Ok, atBoundary.outcome)
            assertEquals(baseline, atBoundary)

            val belowBoundary = ContextCompiler().compile(
                snapshot,
                inputs.copy(budget = ContextBudget(tokenBudget = estimated - 1)),
            )
            assertEquals(ContextCompilerCompileOutcome.ContextWindowExceeded, belowBoundary.outcome)
            assertEquals(baseline.history, belowBoundary.history)
            assertEquals(baseline.currentUserMessage, belowBoundary.currentUserMessage)
            Log.i(TAG, "tokenBudget boundary: estimated=$estimated okAt=$estimated exceededAt=${estimated - 1}")

            assertEquals(snapshot, checkNotNull(loadSnapshot(root, tokenSession)))
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * 用例三：错 session（require 快速失败）与真实 Job 计数中途取消都不发布结果；
     * 结构化诊断只含 outcome，不含会话/正文文本；原库快照两种情形下都还在。
     */
    @Test
    fun wrongSessionAndRealCancellationNeverPublishAndSnapshotSurvives(): Unit = runBlocking {
        val root = freshRoot("job")
        try {
            openChat(root).use { database ->
                Log.i(TAG, "open #1: save plain conversation into real chat_v2")
                SqlChatRepository(database).save(plainConversation(jobSession))
            }
            val snapshot = checkNotNull(loadSnapshot(root, jobSession))

            // A) 错 session：compile 抛 IllegalArgumentException 且不发布结果。
            val failedLogger = RecordingLogger()
            val base = jobInputs(jobSession)
            val mismatch = base.copy(turn = base.turn.copy(sessionId = "$jobSession-other"))
            val failure = runCatching { ContextCompiler(logger = failedLogger).compile(snapshot, mismatch) }
                .exceptionOrNull()
            assertTrue("expected context session mismatch", failure is IllegalArgumentException)
            assertEquals("context session mismatch", failure?.message)
            val failedDiagnostic = failedLogger.records.single().fields.literal()
            assertTrue(failedDiagnostic.contains("\"outcome\":\"failed\""))
            assertFalse(failedDiagnostic.contains(jobSession))
            assertFalse(failedDiagnostic.contains("私有历史行"))
            assertEquals(snapshot, checkNotNull(loadSnapshot(root, jobSession)))
            Log.i(TAG, "wrong session rejected; stored snapshot unchanged")

            // B) 真实 Job 计数中途取消：取消后 join 返回，无结果发布。
            val cancelLogger = RecordingLogger()
            val entered = CompletableDeferred<Unit>()
            val compiler = ContextCompiler(
                counters = {
                    entered.complete(Unit)
                    awaitCancellation()
                },
                logger = cancelLogger,
            )
            val job = async { compiler.compile(snapshot, base) }
            entered.await()
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            val cancelledDiagnostic = cancelLogger.records.single().fields.literal()
            assertTrue(cancelledDiagnostic.contains("\"outcome\":\"cancelled\""))
            assertFalse(cancelledDiagnostic.contains("私有历史行"))
            assertEquals(snapshot, checkNotNull(loadSnapshot(root, jobSession)))
            Log.i(TAG, "cancelled compile published nothing; stored snapshot unchanged")
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- 夹具（形状复用 ContextCompilerTest）----

    /** 用户行 + 助手内容/工具块：真实 details 持久化，call 身份由显式冻结 ReplayMeta 提供。 */
    private fun toolConversation(sessionId: String) = ChatConversation(
        ChatSession(
            id = sessionId,
            mode = "general_chat",
            createdAt = "2026-11-29T09:00:00.000000000+00:00",
            updatedAt = "2026-11-29T09:00:05.000000000+00:00",
            details = SessionDetails(title = "S3.12 reopen", titleLocked = false),
        ),
        listOf(
            ChatMessage("m-s312-user", sessionId, "user", listOf("b-s312-user"), 1L),
            ChatMessage("m-s312-assist", sessionId, "assistant", listOf("b-s312-text", "b-s312-tool"), 2L),
        ),
        listOf(
            ChatBlock("b-s312-user", "m-s312-user", "content", "success", 0L, BlockDetails(content = "第一轮问题")),
            ChatBlock(
                "b-s312-tool",
                "m-s312-assist",
                "mcp_tool",
                "success",
                1L,
                BlockDetails(
                    toolName = "lookup",
                    toolInput = JsonValue.parseObject("""{"q":"错题"}"""),
                    toolOutput = JsonValue.text("真实工具输出"),
                ),
            ),
            ChatBlock("b-s312-text", "m-s312-assist", "content", "success", 0L, BlockDetails(content = "查到了")),
        ),
    )

    private fun imageConversation(sessionId: String) = ChatConversation(
        ChatSession(
            id = sessionId,
            mode = "general_chat",
            createdAt = "2026-11-29T10:00:00.000000000+00:00",
            updatedAt = "2026-11-29T10:00:05.000000000+00:00",
            details = SessionDetails(title = "S3.12 budget", titleLocked = false),
        ),
        listOf(
            ChatMessage(
                "m-s312-b0",
                sessionId,
                "user",
                listOf("b-s312-b0"),
                1L,
                payload = imagePayload("fixture-0", "ref-img-0"),
            ),
            ChatMessage(
                "m-s312-b1",
                sessionId,
                "user",
                listOf("b-s312-b1"),
                2L,
                payload = imagePayload("fixture-1", "ref-img-1"),
            ),
        ),
        listOf(
            ChatBlock("b-s312-b0", "m-s312-b0", "content", "success", 0L, BlockDetails(content = "带图一")),
            ChatBlock("b-s312-b1", "m-s312-b1", "content", "success", 0L, BlockDetails(content = "带图二")),
        ),
    )

    private fun plainConversation(sessionId: String) = ChatConversation(
        ChatSession(
            id = sessionId,
            mode = "general_chat",
            createdAt = "2026-11-29T11:00:00.000000000+00:00",
            updatedAt = "2026-11-29T11:00:05.000000000+00:00",
            details = SessionDetails(title = "S3.12 job", titleLocked = false),
        ),
        listOf(
            ChatMessage("m-s312-j0", sessionId, "user", listOf("b-s312-j0"), 1L),
            ChatMessage("m-s312-j1", sessionId, "assistant", listOf("b-s312-j1"), 2L),
        ),
        listOf(
            ChatBlock("b-s312-j0", "m-s312-j0", "content", "success", 0L, BlockDetails(content = "私有历史行")),
            ChatBlock("b-s312-j1", "m-s312-j1", "content", "success", 0L, BlockDetails(content = "回复正文")),
        ),
    )

    private fun imagePayload(base64: String, ref: String) = MessagePayload(
        metadata = JsonValue.parseObject(
            """{"canonicalContent":[{"type":"image_ref","image_id":"$ref","mime_type":"image/jpeg","pinned":false}]}""",
        ),
        attachments = JsonValue.parse("""[{"type":"image","previewUrl":"data:image/jpeg;base64,$base64"}]"""),
    )

    private fun reopenInputs(sessionId: String) = CompilerInputs(
        turn = ContextTurn(sessionId, "当前问题", "m-s312-draft-user", "m-s312-draft-assistant"),
        prompt = FrozenPrompt("运行事实", stableSystem = "稳定系统前缀"),
        history = ContextHistory(
            replay = ToolPairBuilder.ReplayMeta(
                toolCallIdByBlock = mapOf("b-s312-tool" to "call-s312-1"),
                roundTextByBlock = mapOf("b-s312-tool" to "工具回合"),
            ),
        ),
    )

    private fun budgetInputs(budget: Int) = CompilerInputs(
        turn = ContextTurn(budgetSession, "当前问题", "m-s312-b-draft", "m-s312-b-draft-a"),
        prompt = FrozenPrompt("运行事实"),
        budget = ContextBudget(imageBudget = budget),
    )

    private fun jobInputs(sessionId: String) = CompilerInputs(
        turn = ContextTurn(sessionId, "当前问题", "m-s312-j-draft", "m-s312-j-draft-a"),
        prompt = FrozenPrompt("运行事实", stableSystem = "稳定系统前缀"),
    )

    private fun tokenInputs(sessionId: String) = CompilerInputs(
        turn = ContextTurn(sessionId, "当前问题", "m-s312-t-draft", "m-s312-t-draft-a"),
        prompt = FrozenPrompt("运行事实", stableSystem = "稳定系统前缀"),
    )

    // ---- 真实 cache dir + 真实 CHAT_V2 共享库基建 ----

    private fun freshRoot(label: String): File = Files.createTempDirectory(context.cacheDir.toPath(), "s312-$label-").toFile()

    private fun openChat(root: File) = DatabaseFactory.openShared(
        File(root, "chat_v2.db"),
        SharedDatabase.CHAT_V2,
        BundledMigrationSource(context),
    )

    private suspend fun loadSnapshot(root: File, sessionId: String): TurnSnapshot? = openChat(root).use { database ->
        LoadTurnSnapshot(SqlChatRepository(database))(sessionId)
    }

    private class RecordingLogger : Logger {
        val records = mutableListOf<LogRecord>()

        override fun log(record: LogRecord) {
            records += record
        }
    }

    private companion object {
        const val TAG = "S312ContextReopenDeviceTest"
        const val ISOLATED_APPLICATION_ID = "com.deepstudent.app.s2device"
    }
}
