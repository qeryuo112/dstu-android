package com.deepstudent.app.workspace

import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.editor.EditorTestHost
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.SessionDetails
import com.deepstudent.features.chat.ui.ChatBlockKind
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class S329LongConversationDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val host = EditorTestHost()
    private var hostStarted = false

    @After fun closeHost() {
        if (hostStarted) {
            hostStarted = false
            host.close()
        }
    }

    @Test
    fun longConversationOpensAndScrolls(): Unit = runBlocking<Unit> {
        check(context.packageName == ISOLATED_PACKAGE) { "S329_LONG_ISOLATED_PACKAGE_REQUIRED" }
        val app = context.applicationContext as DstuApplication
        check(app.packageName == ISOLATED_PACKAGE) { "S329_LONG_APPLICATION_PACKAGE_INVALID" }
        val output = File(context.cacheDir, OUTPUT_NAME)
        if (output.exists()) check(output.delete()) { "S329_LONG_OLD_OUTPUT_DELETE_FAILED" }

        val nonce = UUID.randomUUID().toString().replace("-", "")
        val longSessionId = "sess_s329_long_$nonce"
        val shortSessionId = "sess_s329_short_$nonce"
        val longConversation = syntheticConversation(longSessionId, LONG_MESSAGE_COUNT, long = true)
        val shortConversation = syntheticConversation(shortSessionId, SHORT_MESSAGE_COUNT, long = false)
        val corpusSha256 = corpusSha256(longConversation.bodies)
        val samples = JSONArray()
        val record = JSONObject()
            .put("corpusSha256", corpusSha256)
            .put("messageCount", LONG_MESSAGE_COUNT)
            .put("warmup", WARMUP_COUNT)
            .put("iterations", ITERATION_COUNT)
            .put("rawSamples", samples)
        writeSamples(output, record)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var activeController: ChatWorkspaceController? = null
        var primaryFailure: Throwable? = null
        var sampleIndex = -1
        var stage = "persist-seed"
        val startedAt = System.nanoTime()
        try {
            val storage = app.storage()
            check(storage.chatRepository.load(longSessionId) == null) { "S329_LONG_SESSION_COLLISION" }
            check(storage.chatRepository.load(shortSessionId) == null) { "S329_SHORT_SESSION_COLLISION" }
            storage.chatRepository.save(shortConversation.conversation)
            storage.chatRepository.save(longConversation.conversation)

            stage = "workspace"
            val ports = app.workspace()
            host.start()
            hostStarted = true
            awaitTag("workspace-open-chat")
            compose.onNodeWithTag("workspace-open-chat").performScrollTo().performClick()
            awaitTag("native-workspace")
            if (ports.workspace.state.value.layout.activePanel()?.key != WorkspacePanelKeys.Chat) {
                compose.onNodeWithTag("workspace-tab-chat").performScrollTo().performClick()
            }
            compose.waitUntil(OPEN_TIMEOUT_MS) {
                ports.workspace.state.value.layout.activePanel()?.key == WorkspacePanelKeys.Chat
            }
            awaitTag("chat-surface")
            val panel = ports.workspace.state.value.layout.activePanel()
                ?.takeIf { it.key == WorkspacePanelKeys.Chat }
                ?: error("S329_LONG_ACTIVE_CHAT_PANEL_MISSING")
            val controller = ports.chatController(panel.id, ports.chatDrafts(panel.id))
                ?: error("S329_LONG_CHAT_CONTROLLER_MISSING")
            activeController = controller
            check(controller === ports.chatController(panel.id, ports.chatDrafts(panel.id))) {
                "S329_LONG_CHAT_CONTROLLER_INSTANCE_MISMATCH"
            }

            for (index in 0 until WARMUP_COUNT + ITERATION_COUNT) {
                sampleIndex = index
                val shortOpened = openAndConfirmShort(scope, controller, shortConversation, index)
                check(shortOpened.conversation.messages.size == SHORT_MESSAGE_COUNT) { "S329_LONG_SHORT_STATE_INVALID" }

                stage = "open-long-state"
                val longOpenStartedNs = System.nanoTime()
                val openState = launchOpenSession(scope, controller, longConversation)
                val longOpenStateEndedNs = awaitOpenState(openState, OPEN_TIMEOUT_MS)
                val openStateMs = elapsedMs(longOpenStartedNs, longOpenStateEndedNs)

                stage = "open-long-visible"
                awaitVisibleBlock(longConversation.lastBlockId, longConversation.bodies.last())
                val longOpenVisibleEndedNs = System.nanoTime()
                val openVisibleMs = elapsedMs(longOpenStartedNs, longOpenVisibleEndedNs)

                stage = "scroll-first"
                val scrollFirst = scrollToMessage(0, longConversation)
                stage = "scroll-middle"
                val scrollMiddle = scrollToMessage(LONG_MESSAGE_COUNT / 2, longConversation)
                stage = "scroll-last"
                val scrollLast = scrollToMessage(LONG_MESSAGE_COUNT - 1, longConversation)

                stage = "projection"
                verifyControllerProjection(controller, longConversation)
                check(controller.state.value.errorCode == null) { "S329_LONG_CONTROLLER_ERROR_STATE" }

                samples.put(
                    sampleJson(
                        index = index,
                        openStartedNs = longOpenStartedNs,
                        openStateEndedNs = longOpenStateEndedNs,
                        openVisibleEndedNs = longOpenVisibleEndedNs,
                        openStateMs = openStateMs,
                        openVisibleMs = openVisibleMs,
                        scrollFirst = scrollFirst,
                        scrollMiddle = scrollMiddle,
                        scrollLast = scrollLast,
                    ),
                )
                writeSamples(output, record)
                Log.i(TAG, "stage=sample index=$index result=recorded elapsedMs=${elapsedMs(startedAt, System.nanoTime())}")
            }

            stage = "readback"
            val longReadback = withTimeout(READBACK_TIMEOUT_MS) {
                checkNotNull(ports.conversations).history.snapshot(longSessionId)
                    ?: error("S329_LONG_HISTORY_MISSING")
            }
            val shortReadback = withTimeout(READBACK_TIMEOUT_MS) {
                checkNotNull(ports.conversations).history.snapshot(shortSessionId)
                    ?: error("S329_SHORT_HISTORY_MISSING")
            }
            verifyReadback(longReadback.conversation, longConversation)
            verifyReadback(shortReadback.conversation, shortConversation)
            record.put("readbackVerified", true)
            writeSamples(output, record)
            Log.i(TAG, "stage=complete index=$sampleIndex result=passed elapsedMs=${elapsedMs(startedAt, System.nanoTime())}")
        } catch (failure: Throwable) {
            if (failure is CancellationException || failure is VirtualMachineError || failure is ThreadDeath || failure is LinkageError) {
                primaryFailure = failure
                throw failure
            }
            val code = safeFailureCode(failure)
            val source = failureLocation(failure)
            val reported = AssertionError("S329_LONG_STAGE_${stage}_INDEX_${sampleIndex}_CODE_${code}_AT_$source")
            primaryFailure = reported
            Log.e(TAG, "stage=$stage index=$sampleIndex code=$code source=$source result=failed")
            throw reported
        } finally {
            var cleanupFailure = false
            try {
                scope.coroutineContext[Job]?.cancelAndJoin()
            } catch (_: Throwable) {
                cleanupFailure = true
            }
            try {
                if (hostStarted) {
                    hostStarted = false
                    host.close()
                }
            } catch (_: Throwable) {
                cleanupFailure = true
            }
            if (cleanupFailure) {
                val error = AssertionError("S329_LONG_CLEANUP_FAILED_AT_${currentFailureLocation()}")
                val original = primaryFailure
                if (original == null) throw error else original.addSuppressed(error)
            }
        }
    }

    private suspend fun openAndConfirmShort(
        scope: CoroutineScope,
        controller: ChatWorkspaceController,
        history: SyntheticHistory,
        index: Int,
    ): com.deepstudent.features.chat.ui.ChatWorkspaceState {
        val stateReady = launchOpenSession(scope, controller, history)
        awaitOpenState(stateReady, OPEN_TIMEOUT_MS)
        val state = controller.state.value
        check(state.errorCode == null) { "S329_LONG_SHORT_CONTROLLER_ERROR_STATE" }
        check(state.conversation.sessionId == history.sessionId) { "S329_LONG_SHORT_SESSION_MISMATCH" }
        check(state.conversation.messages.size == SHORT_MESSAGE_COUNT) { "S329_LONG_SHORT_COUNT_INVALID" }
        verifyControllerProjection(controller, history)
        awaitVisibleBlock(history.lastBlockId, history.bodies.last())
        Log.i(TAG, "stage=open-short index=$index result=visible")
        return state
    }

    private fun launchOpenSession(
        scope: CoroutineScope,
        controller: ChatWorkspaceController,
        history: SyntheticHistory,
    ): CompletableDeferred<Long> {
        val completedAt = CompletableDeferred<Long>()
        scope.launch {
            try {
                controller.openSession(history.sessionId)
                val projected = controller.state.value
                check(projected.errorCode == null) { "S329_LONG_OPEN_ERROR_STATE" }
                check(projected.conversation.sessionId == history.sessionId) { "S329_LONG_OPEN_SESSION_MISMATCH" }
                check(projected.conversation.messages.size == history.messages.size) { "S329_LONG_OPEN_COUNT_INVALID" }
                check(projected.conversation.messages.firstOrNull()?.id == history.messages.first().id) {
                    "S329_LONG_OPEN_FIRST_ID_INVALID"
                }
                check(projected.conversation.messages.lastOrNull()?.id == history.messages.last().id) {
                    "S329_LONG_OPEN_LAST_ID_INVALID"
                }
                completedAt.complete(System.nanoTime())
            } catch (failure: Throwable) {
                completedAt.completeExceptionally(failure)
            }
        }
        return completedAt
    }

    private suspend fun awaitOpenState(opened: CompletableDeferred<Long>, timeoutMs: Long): Long {
        compose.waitUntil(timeoutMs) { opened.isCompleted }
        return withTimeout(OPEN_STATE_AWAIT_MS) { opened.await() }
    }

    private fun scrollToMessage(index: Int, history: SyntheticHistory): ScrollTiming {
        val startedNs = System.nanoTime()
        compose.onNodeWithTag(MESSAGE_LIST_TAG).performScrollToIndex(index)
        awaitVisibleBlock(history.blockIds[index], history.bodies[index])
        val endedNs = System.nanoTime()
        return ScrollTiming(startedNs, endedNs, elapsedMs(startedNs, endedNs))
    }

    private fun awaitVisibleBlock(blockId: String, expectedText: String) {
        val tag = blockToggleTag(blockId)
        compose.waitUntil(VISIBLE_TIMEOUT_MS) {
            val nodes = compose.onAllNodesWithTag(tag).fetchSemanticsNodes()
            nodes.size == 1 && nodes.single().config[SemanticsProperties.Text].any { it.text == expectedText }
        }
        compose.onNodeWithTag(tag).assertIsDisplayed().assertTextEquals(expectedText)
    }

    private fun verifyControllerProjection(controller: ChatWorkspaceController, expected: SyntheticHistory) {
        val actual = controller.state.value.conversation.messages
        check(actual.size == expected.messages.size) { "S329_LONG_PROJECTION_COUNT_INVALID" }
        check(actual.map { it.id }.distinct().size == actual.size) { "S329_LONG_PROJECTION_DUPLICATE_ID" }
        actual.forEachIndexed { index, message ->
            val expectedMessage = expected.messages[index]
            check(message.id == expectedMessage.id) { "S329_LONG_PROJECTION_ID_ORDER_INVALID" }
            check(message.role == expectedMessage.role) { "S329_LONG_PROJECTION_ROLE_INVALID" }
            check(message.blocks.size == 1) { "S329_LONG_PROJECTION_BLOCK_COUNT_INVALID" }
            val block = message.blocks.single()
            check(block.id == expected.blockIds[index]) { "S329_LONG_PROJECTION_BLOCK_ID_INVALID" }
            check(block.kind == ChatBlockKind.CONTENT && block.status == "success") {
                "S329_LONG_PROJECTION_BLOCK_STATE_INVALID"
            }
            check(block.text == expected.bodies[index]) { "S329_LONG_PROJECTION_BODY_INVALID" }
        }
    }

    private fun verifyReadback(actual: ChatConversation, expected: SyntheticHistory) {
        check(actual.session.id == expected.sessionId) { "S329_LONG_READBACK_SESSION_INVALID" }
        check(actual.messages.size == expected.messages.size) { "S329_LONG_READBACK_MESSAGE_COUNT_INVALID" }
        check(actual.blocks.size == expected.blockIds.size) { "S329_LONG_READBACK_BLOCK_COUNT_INVALID" }
        check(actual.messages.map { it.id } == expected.messages.map { it.id }) {
            "S329_LONG_READBACK_MESSAGE_ORDER_INVALID"
        }
        val blocksById = actual.blocks.associateBy { it.id }
        check(blocksById.size == expected.blockIds.size) { "S329_LONG_READBACK_DUPLICATE_BLOCK_ID" }
        actual.messages.forEachIndexed { index, message ->
            val expectedMessage = expected.messages[index]
            val expectedBlockId = expected.blockIds[index]
            check(message.sessionId == expected.sessionId && message.id == expectedMessage.id) {
                "S329_LONG_READBACK_MESSAGE_OWNER_INVALID"
            }
            check(message.role == expectedMessage.role && message.blockIds == listOf(expectedBlockId)) {
                "S329_LONG_READBACK_MESSAGE_LINK_INVALID"
            }
            val block = blocksById[expectedBlockId] ?: error("S329_LONG_READBACK_BLOCK_MISSING")
            check(block.messageId == message.id && block.type == "content" && block.status == "success") {
                "S329_LONG_READBACK_BLOCK_OWNER_INVALID"
            }
            check(block.blockIndex == 0L && block.details.content == expected.bodies[index]) {
                "S329_LONG_READBACK_BODY_INVALID"
            }
        }
    }

    private fun sampleJson(
        index: Int,
        openStartedNs: Long,
        openStateEndedNs: Long,
        openVisibleEndedNs: Long,
        openStateMs: Double,
        openVisibleMs: Double,
        scrollFirst: ScrollTiming,
        scrollMiddle: ScrollTiming,
        scrollLast: ScrollTiming,
    ): JSONObject = JSONObject()
        .put("index", index)
        .put("warmup", index < WARMUP_COUNT)
        .put("messageCount", LONG_MESSAGE_COUNT)
        .put("openStartedMonotonicNs", openStartedNs)
        .put("openStateEndedMonotonicNs", openStateEndedNs)
        .put("openVisibleEndedMonotonicNs", openVisibleEndedNs)
        .put("openStateMs", openStateMs)
        .put("openVisibleMs", openVisibleMs)
        .put("scrollFirstMs", scrollFirst.elapsedMs)
        .put("scrollFirstStartedMonotonicNs", scrollFirst.startedMonotonicNs)
        .put("scrollFirstEndedMonotonicNs", scrollFirst.endedMonotonicNs)
        .put("scrollMiddleMs", scrollMiddle.elapsedMs)
        .put("scrollMiddleStartedMonotonicNs", scrollMiddle.startedMonotonicNs)
        .put("scrollMiddleEndedMonotonicNs", scrollMiddle.endedMonotonicNs)
        .put("scrollLastMs", scrollLast.elapsedMs)
        .put("scrollLastStartedMonotonicNs", scrollLast.startedMonotonicNs)
        .put("scrollLastEndedMonotonicNs", scrollLast.endedMonotonicNs)
        .put(
            "integrity",
            JSONObject()
                .put("projectedIdsRolesBodiesAndBlockLinksVerified", true)
                .put("noDuplicateMessageIds", true)
                .put("oneSuccessfulContentBlockPerMessage", true)
                .put("automaticLastMessageVisible", true)
                .put("firstMiddleLastScrollVisible", true),
        )

    private fun syntheticConversation(sessionId: String, count: Int, long: Boolean): SyntheticHistory {
        val now = Instant.now().toString()
        val messages = ArrayList<ChatMessage>(count)
        val blocks = ArrayList<ChatBlock>(count)
        val bodies = ArrayList<String>(count)
        val blockIds = ArrayList<String>(count)
        repeat(count) { index ->
            val messageId = "$sessionId-msg-$index"
            val blockId = "$sessionId-blk-$index"
            val role = if (index % 2 == 0) "user" else "assistant"
            val text = if (long) LONG_BODY_PREFIX + index + LONG_BODY_SUFFIX else "$SHORT_BODY_PREFIX$index-short conversation body"
            messages += ChatMessage(messageId, sessionId, role, listOf(blockId), index.toLong() + 1L)
            blocks += ChatBlock(
                id = blockId,
                messageId = messageId,
                type = "content",
                status = "success",
                blockIndex = 0L,
                details = BlockDetails(content = text),
            )
            bodies += text
            blockIds += blockId
        }
        val title = if (long) "S329 synthetic long conversation" else "S329 synthetic short conversation"
        val session = ChatSession(
            id = sessionId,
            mode = "general_chat",
            createdAt = now,
            updatedAt = now,
            details = SessionDetails(title = title),
        )
        return SyntheticHistory(sessionId, ChatConversation(session, messages, blocks), messages, bodies, blockIds)
    }

    private fun corpusSha256(lines: List<String>): String = MessageDigest.getInstance("SHA-256")
        .digest(lines.joinToString("\n").toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun writeSamples(file: File, record: JSONObject) {
        file.writeText(record.toString(2), Charsets.UTF_8)
    }

    private fun awaitTag(tag: String) {
        compose.waitUntil(OPEN_TIMEOUT_MS) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun blockToggleTag(blockId: String) = "chat-block-toggle-$blockId"

    private fun safeFailureCode(failure: Throwable): String =
        SAFE_FAILURE_CODE.find(failure.message.orEmpty())?.value ?: "S329_LONG_UNCLASSIFIED_FAILURE"

    private fun failureLocation(failure: Throwable): String =
        failure.stackTrace.firstOrNull { it.fileName == "S329LongConversationDeviceTest.kt" }
            ?.let { "S329LongConversationDeviceTest.kt:${it.lineNumber}" }
            ?: "S329LongConversationDeviceTest.kt:1"

    private fun currentFailureLocation(): String = Throwable().stackTrace.firstOrNull { it.fileName == "S329LongConversationDeviceTest.kt" }
        ?.let { "S329LongConversationDeviceTest.kt:${it.lineNumber}" }
        ?: "S329LongConversationDeviceTest.kt:1"

    private fun elapsedMs(startedNs: Long, endedNs: Long): Double {
        check(endedNs >= startedNs) { "S329_LONG_MONOTONIC_CLOCK_REGRESSION" }
        return (endedNs - startedNs) / NANOS_PER_MILLI.toDouble()
    }

    private data class SyntheticHistory(
        val sessionId: String,
        val conversation: ChatConversation,
        val messages: List<ChatMessage>,
        val bodies: List<String>,
        val blockIds: List<String>,
    ) {
        val lastBlockId: String get() = blockIds.last()
    }

    private data class ScrollTiming(val startedMonotonicNs: Long, val endedMonotonicNs: Long, val elapsedMs: Double)

    private companion object {
        const val TAG = "S329LongConversation"
        const val ISOLATED_PACKAGE = "com.deepstudent.app.s2device"
        const val OUTPUT_NAME = "s329-long.json"
        const val MESSAGE_LIST_TAG = "chat-messages"
        const val WARMUP_COUNT = 3
        const val ITERATION_COUNT = 30
        const val LONG_MESSAGE_COUNT = 512
        const val SHORT_MESSAGE_COUNT = 2
        const val LONG_BODY_PREFIX = "S329-"
        val LONG_BODY_SUFFIX = "-" + "长会话内容".repeat(12)
        const val SHORT_BODY_PREFIX = "S329-short-"
        const val OPEN_TIMEOUT_MS = 60_000L
        const val VISIBLE_TIMEOUT_MS = 60_000L
        const val OPEN_STATE_AWAIT_MS = 2_000L
        const val READBACK_TIMEOUT_MS = 120_000L
        const val CLEANUP_TIMEOUT_MS = 5_000L
        const val NANOS_PER_MILLI = 1_000_000L
        val SAFE_FAILURE_CODE = Regex("S329_[A-Z0-9_]+")
    }
}
