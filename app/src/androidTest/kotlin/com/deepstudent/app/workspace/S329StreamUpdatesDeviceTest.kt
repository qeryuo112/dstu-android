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
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.editor.EditorTestHost
import com.deepstudent.features.chat.ui.ChatBlockKind
import com.deepstudent.features.chat.ui.ChatModelTarget
import com.deepstudent.features.chat.ui.ChatProfileDraft
import com.deepstudent.features.chat.ui.ChatVendorDraft
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class S329StreamUpdatesDeviceTest {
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
    fun fixedSseUpdatesReachChatFrames(): Unit = runBlocking<Unit> {
        check(context.packageName == ISOLATED_PACKAGE) { "S329_ISOLATED_PACKAGE_REQUIRED" }
        val output = File(context.cacheDir, OUTPUT_NAME)
        if (output.exists()) check(output.delete()) { "S329_PREVIOUS_SAMPLE_DELETE_FAILED" }
        val app = context.applicationContext as DstuApplication
        check(app.packageName == ISOLATED_PACKAGE) { "S329_APPLICATION_PACKAGE_INVALID" }
        val samples = JSONArray()
        val record = JSONObject()
            .put("inputCorpus", "UTF-8 SSE event bytes including deterministic comment alignment; before HTTP chunk framing")
            .put("corpusSha256", S329StreamLoopback.corpusSha256())
            .put("chunkWidthBytes", CHUNK_WIDTH_BYTES)
            .put("warmup", WARMUP_COUNT)
            .put("iterations", ITERATION_COUNT)
            .put("rawSamples", samples)
        writeSamples(output, record)

        val loopback = S329StreamLoopback()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var observer: Job? = null
        var trace: S329StreamFrameTrace? = null
        var activeController: ChatWorkspaceController? = null
        var serverWorker: Thread? = null
        val seenSessions = mutableSetOf<String>()
        var sampleIndex = -1
        var stage = "workspace"
        var primaryFailure: Throwable? = null
        val appStartedAt = System.nanoTime()
        try {
            val ports = app.workspace()
            host.start()
            hostStarted = true
            awaitTag("workspace-open-chat")
            compose.onNodeWithTag("workspace-open-chat").performScrollTo().performClick()
            awaitTag("native-workspace")
            if (ports.workspace.state.value.layout.activePanel()?.key != WorkspacePanelKeys.Chat) {
                compose.onNodeWithTag("workspace-tab-chat").performScrollTo().performClick()
            }
            compose.waitUntil(WAIT_TIMEOUT_MS) {
                ports.workspace.state.value.layout.activePanel()?.key == WorkspacePanelKeys.Chat
            }
            awaitTag("chat-surface")
            val panel = ports.workspace.state.value.layout.activePanel()
                ?.takeIf { it.key == WorkspacePanelKeys.Chat }
                ?: error("S329_ACTIVE_CHAT_PANEL_MISSING")
            val controller = ports.chatController(panel.id, ports.chatDrafts(panel.id))
                ?: error("S329_FORMAL_CHAT_CONTROLLER_MISSING")
            activeController = controller
            check(controller === ports.chatController(panel.id, ports.chatDrafts(panel.id))) {
                "S329_CHAT_CONTROLLER_INSTANCE_MISMATCH"
            }
            val activity = host.activity
            val activeTrace = S329StreamFrameTrace(activity, controller)
            trace = activeTrace
            observer = scope.launch { controller.state.collect(activeTrace::observeState) }
            instrumentation.runOnMainSync {
                controller.ensureTarget()
                controller.updateTarget(
                    0,
                    ChatModelTarget(
                        vendor = ChatVendorDraft(
                            providerType = "custom",
                            protocol = "openai_chat_completions",
                            authMode = "none",
                            credentialReference = "",
                            baseUrl = "http://127.0.0.1:${loopback.port}/v1",
                        ),
                        profile = ChatProfileDraft(
                            configId = "cfg_s329_stream",
                            model = MODEL,
                            window = "32768",
                            tools = false,
                        ),
                    ),
                )
            }
            val configuredTarget = controller.state.value.composer.targets.singleOrNull()
                ?: error("S329_MODEL_TARGET_COUNT_INVALID")
            check(
                configuredTarget.vendor.protocol == "openai_chat_completions" &&
                    configuredTarget.vendor.baseUrl == "http://127.0.0.1:${loopback.port}/v1" &&
                    configuredTarget.vendor.authMode == "none" && configuredTarget.vendor.credentialReference.isEmpty() &&
                    configuredTarget.profile.model == MODEL && configuredTarget.profile.window == "32768" &&
                    !configuredTarget.profile.tools,
            ) { "S329_MODEL_TARGET_PROFILE_INVALID" }
            Log.i(TAG, "stage=workspace index=-1 result=ready elapsedMs=${elapsedMs(appStartedAt)}")

            for (index in 0 until WARMUP_COUNT + ITERATION_COUNT) {
                sampleIndex = index
                val sampleStartedAt = System.nanoTime()
                val requestCountBefore = loopback.acceptedRequestCount()
                stage = "draft"
                val currentTrace = checkNotNull(trace)
                lateinit var sessionId: String
                instrumentation.runOnMainSync {
                    controller.startDraftSession()
                    controller.updatePrompt(PROMPT)
                    sessionId = checkNotNull(controller.state.value.conversation.sessionId)
                    check(seenSessions.add(sessionId)) { "S329_SESSION_REUSED" }
                    currentTrace.beginSample(index, sessionId)
                }
                val serverResult = CompletableDeferred<S329RequestReceipt>()
                val serverDone = CountDownLatch(1)
                serverWorker = Thread({
                    try {
                        serverResult.complete(loopback.serve(index, currentTrace))
                    } catch (failure: Throwable) {
                        serverResult.completeExceptionally(failure)
                    } finally {
                        serverDone.countDown()
                    }
                }, "s329-loopback-$index").apply {
                    isDaemon = true
                    start()
                }

                stage = "send"
                val sendAccepted = CompletableDeferred<Unit>()
                instrumentation.runOnMainSync {
                    scope.launch {
                        currentTrace.markSendStarted(System.nanoTime())
                        try {
                            controller.send()
                            sendAccepted.complete(Unit)
                        } catch (failure: Throwable) {
                            sendAccepted.completeExceptionally(failure)
                        }
                    }
                }
                compose.waitUntil(SAMPLE_TIMEOUT_MS) { sendAccepted.isCompleted || currentTrace.failureReady() }
                withTimeout(SIGNAL_AWAIT_TIMEOUT_MS) { sendAccepted.await() }
                Log.i(TAG, "stage=send index=$index result=accepted elapsedMs=${elapsedMs(sampleStartedAt)}")

                stage = "prefix-1"
                val firstTokenNs = awaitStateWithCompose(currentTrace, 1)
                val sendStartedNs = currentTrace.sendStartedMonotonicNs()
                check(firstTokenNs >= sendStartedNs) { "S329_FIRST_TOKEN_CLOCK_INVALID" }
                val firstTokenMs = (firstTokenNs - sendStartedNs) / NANOS_PER_MILLI.toDouble()
                awaitPresentedWithCompose(currentTrace, 1)
                confirmVisiblePrefix(controller, currentTrace, 1, "星")
                Log.i(TAG, "stage=prefix-1 index=$index result=presented elapsedMs=${elapsedMs(sampleStartedAt)}")

                stage = "prefix-2"
                awaitPresentedWithCompose(currentTrace, 2)
                confirmVisiblePrefix(controller, currentTrace, 2, "星河")
                Log.i(TAG, "stage=prefix-2 index=$index result=presented elapsedMs=${elapsedMs(sampleStartedAt)}")

                stage = "prefix-3"
                awaitPresentedWithCompose(currentTrace, 3)
                confirmVisiblePrefix(controller, currentTrace, 3, FINAL_TEXT)
                Log.i(TAG, "stage=prefix-3 index=$index result=presented elapsedMs=${elapsedMs(sampleStartedAt)}")

                stage = "completion"
                compose.waitUntil(SAMPLE_TIMEOUT_MS) {
                    val state = controller.state.value
                    (
                        state.conversation.sessionId == sessionId && !state.conversation.running &&
                            state.conversation.terminal == "COMPLETED"
                        ) || currentTrace.failureReady()
                }
                val completed = controller.state.value
                check(completed.conversation.terminal == "COMPLETED") { "S329_COMPLETION_SIGNAL_FAILED" }
                check(completed.conversation.sessionId == sessionId) { "S329_COMPLETED_SESSION_MISMATCH" }
                check(serverDone.await(SAMPLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "S329_LOOPBACK_TIMEOUT" }
                checkNotNull(serverWorker).join(5_000)
                check(serverWorker?.isAlive == false) { "S329_LOOPBACK_THREAD_STALLED" }
                serverWorker = null
                val request = serverResult.await()
                val requestCountAfter = loopback.acceptedRequestCount()
                val requestCountDelta = requestCountAfter - requestCountBefore
                check(requestCountDelta == 1 && request.requestCount == requestCountAfter) {
                    "S329_REQUEST_COUNT_DELTA_INVALID"
                }
                check(request.inputEventSequence == S329StreamLoopback.EXPECTED_INPUT_EVENT_SEQUENCE) {
                    "S329_INPUT_EVENT_SEQUENCE_INVALID"
                }
                val historyView = withTimeout(SAMPLE_TIMEOUT_MS) {
                    var snapshot: com.deepstudent.features.chat.api.ChatHistoryView? = null
                    while (snapshot == null || snapshot.conversation.messages.none { it.role == "assistant" }) {
                        snapshot = checkNotNull(ports.conversations).history.snapshot(sessionId)
                        if (snapshot == null || snapshot.conversation.messages.none { it.role == "assistant" }) {
                            kotlinx.coroutines.delay(POLL_INTERVAL_MS)
                        }
                    }
                    snapshot
                }
                val conversation = historyView.conversation
                val users = conversation.messages.filter { it.role == "user" }
                val assistants = conversation.messages.filter { it.role == "assistant" }
                val user = users.singleOrNull() ?: error("S329_USER_MESSAGE_COUNT_INVALID")
                val userBody = conversation.blocks.singleOrNull { it.messageId == user.id && it.type == "content" }
                    ?: error("S329_USER_BODY_BLOCK_COUNT_INVALID")
                val assistant = assistants.singleOrNull() ?: error("S329_ASSISTANT_MESSAGE_COUNT_INVALID")
                val assistantBlocks = conversation.blocks.filter { it.messageId == assistant.id && it.type == "content" }
                val assistantBody = assistantBlocks.singleOrNull() ?: error("S329_ASSISTANT_BODY_BLOCK_COUNT_INVALID")
                check(conversation.messages.size == 2 && users.size == 1 && assistants.size == 1) {
                    "S329_MESSAGE_COUNT_INVALID"
                }
                check(userBody.details.content == PROMPT && userBody.status == "success") {
                    "S329_PERSISTED_USER_BODY_INVALID"
                }
                check(assistantBody.details.content == FINAL_TEXT && assistantBody.status == "success") {
                    "S329_PERSISTED_BODY_INVALID"
                }
                assertFinalBodyVisible(assistantBody.id)
                check(requestCountDelta == 1 && request.endpointPathValid && request.contentLengthValid) {
                    "S329_REQUEST_COUNT_OR_PATH_INVALID"
                }
                check(request.streamEnabled && request.modelValid && request.promptValid && request.toolsOmitted) {
                    "S329_REQUEST_PROFILE_INVALID"
                }
                check(request.authorizationHeaderAbsent && request.apiKeyHeaderAbsent) { "S329_REQUEST_CREDENTIAL_PRESENT" }
                check(request.responseChunkCount > 0 && request.responseBodyBytes > 0) { "S329_RESPONSE_NOT_CHUNKED" }
                val frameSample = currentTrace.finishSample()
                check(frameSample.updates.map(S329UpdateFrame::prefixIndex) == listOf(1, 2, 3)) {
                    "S329_UPDATE_SEQUENCE_INVALID"
                }
                check(frameSample.updates.all { it.assistantMessageCount == 1 && it.assistantBodyBlockCount == 1 }) {
                    "S329_UPDATE_STATE_INVALID"
                }
                check(frameSample.updates.map(S329UpdateFrame::frameId).toSet().size == 3) { "S329_FRAME_REUSED" }
                val updateFrameMs = frameSample.updates.maxOf { it.frameTotalDurationNs / NANOS_PER_MILLI.toDouble() }
                val sampleJson = sampleJson(
                    index,
                    firstTokenMs,
                    updateFrameMs,
                    frameSample,
                    request,
                    requestCountBefore,
                    requestCountAfter,
                    requestCountDelta,
                    sampleStartedAt,
                )
                samples.put(sampleJson)
                writeSamples(output, record)
                Log.i(TAG, "stage=sample index=$index result=recorded elapsedMs=${elapsedMs(sampleStartedAt)}")
            }
            check(samples.length() == WARMUP_COUNT + ITERATION_COUNT) { "S329_SAMPLE_COUNT_INVALID" }
            check(loopback.acceptedRequestCount() == WARMUP_COUNT + ITERATION_COUNT) {
                "S329_TOTAL_REQUEST_COUNT_INVALID"
            }
            Log.i(TAG, "stage=complete index=$sampleIndex result=passed elapsedMs=${elapsedMs(appStartedAt)}")
        } catch (failure: Throwable) {
            if (failure is CancellationException || failure is VirtualMachineError || failure is ThreadDeath || failure is LinkageError) {
                primaryFailure = failure
                throw failure
            }
            val code = safeFailureCode(failure)
            val location = failureLocation(failure)
            val reported = AssertionError("S329_STAGE_${stage}_INDEX_${sampleIndex}_CODE_${code}_AT_$location")
            primaryFailure = reported
            Log.e(TAG, "stage=$stage index=$sampleIndex code=$code source=$location result=failed elapsedMs=${elapsedMs(appStartedAt)}")
            throw reported
        } finally {
            var cleanupFailed = false
            try {
                trace?.close()
            } catch (_: Throwable) {
                cleanupFailed = true
            }
            try {
                loopback.close()
            } catch (_: Throwable) {
                cleanupFailed = true
            }
            try {
                if (activeController?.state?.value?.conversation?.running == true) {
                    withContext(Dispatchers.Main.immediate) {
                        withTimeout(CLEANUP_TIMEOUT_MS) { checkNotNull(activeController).cancel() }
                    }
                }
            } catch (_: Throwable) {
                cleanupFailed = true
            }
            try {
                observer?.cancelAndJoin()
            } catch (_: Throwable) {
                cleanupFailed = true
            }
            try {
                scope.coroutineContext[Job]?.cancelAndJoin()
            } catch (_: Throwable) {
                cleanupFailed = true
            }
            try {
                serverWorker?.join(5_000)
                if (serverWorker?.isAlive == true) cleanupFailed = true
            } catch (_: Throwable) {
                cleanupFailed = true
            }
            try {
                if (hostStarted) {
                    hostStarted = false
                    host.close()
                }
            } catch (_: Throwable) {
                cleanupFailed = true
            }
            if (cleanupFailed) {
                val cleanupFailure = AssertionError("S329_CLEANUP_FAILED_AT_${currentFailureLocation()}")
                val primary = primaryFailure
                if (primary == null) throw cleanupFailure else primary.addSuppressed(cleanupFailure)
            }
        }
    }

    private fun sampleJson(
        index: Int,
        firstTokenMs: Double,
        updateFrameMs: Double,
        sample: S329FrameSample,
        request: S329RequestReceipt,
        requestCountBefore: Int,
        requestCountAfter: Int,
        requestCountDelta: Int,
        sampleStartedAt: Long,
    ): JSONObject = JSONObject()
        .put("index", index)
        .put("warmup", index < WARMUP_COUNT)
        .put("firstTokenMs", firstTokenMs)
        .put("updateFrameMs", updateFrameMs)
        .put("eventSequence", JSONArray(sample.updates.map(S329UpdateFrame::prefixIndex)))
        .put("inputEventSequence", JSONArray(request.inputEventSequence))
        .put("sendStartedMonotonicNs", sample.sendStartedMonotonicNs)
        .put("refreshRateHz", sample.refreshRateHz)
        .put("elapsedMs", elapsedMs(sampleStartedAt))
        .put(
            "updates",
            JSONArray().apply {
                sample.updates.forEach { update ->
                    put(
                        JSONObject()
                            .put("prefixIndex", update.prefixIndex)
                            .put("stateObservedMonotonicNs", update.stateObservedMonotonicNs)
                            .put("assistantMessageCount", update.assistantMessageCount)
                            .put("assistantBodyBlockCount", update.assistantBodyBlockCount)
                            .put("drawMonotonicNs", update.drawMonotonicNs)
                            .put("frameId", update.frameId)
                            .put("frameStartMonotonicNs", update.frameStartMonotonicNs)
                            .put("frameTimestampSource", update.frameTimestampSource)
                            .put("uiSemanticsVerifiedMonotonicNs", update.uiSemanticsVerifiedMonotonicNs)
                            .put("frameTotalDurationNs", update.frameTotalDurationNs)
                            .put("frameTotalDurationMs", update.frameTotalDurationNs / NANOS_PER_MILLI.toDouble())
                            .put("frameDroppedReports", update.frameDroppedReports)
                            .put("intervalFrameCount", update.intervalFrameCount)
                            .put("intervalTotalFrameDurationNs", update.intervalTotalFrameDurationNs)
                            .put("droppedFrameCount", update.droppedFrameCount)
                            .put("intervalDroppedFrameReports", update.intervalDroppedFrameReports),
                    )
                }
            },
        )
        .put(
            "request",
            JSONObject()
                .put("requestCount", request.requestCount)
                .put("requestCountBefore", requestCountBefore)
                .put("requestCountAfter", requestCountAfter)
                .put("requestCountDelta", requestCountDelta)
                .put("contentLength", request.contentLength)
                .put("requestBodyBytes", request.requestBodyBytes)
                .put("endpointPathValid", request.endpointPathValid)
                .put("contentLengthValid", request.contentLengthValid)
                .put("streamEnabled", request.streamEnabled)
                .put("modelValid", request.modelValid)
                .put("promptValid", request.promptValid)
                .put("toolsOmitted", request.toolsOmitted)
                .put("authorizationHeaderAbsent", request.authorizationHeaderAbsent)
                .put("apiKeyHeaderAbsent", request.apiKeyHeaderAbsent)
                .put("responseChunkCount", request.responseChunkCount)
                .put("responseBodyBytes", request.responseBodyBytes),
        )
        .put(
            "verification",
            JSONObject()
                .put("completed", true)
                .put("exactlyOneUserAndAssistant", true)
                .put("requestCountDeltaOne", true)
                .put("persistedUserPromptMatches", true)
                .put("singleAssistantContentBlock", true)
                .put("persistedFinalBodyMatches", true)
                .put("threeDistinctFrames", true)
                .put("threeUiPrefixesConfirmed", true),
        )

    private fun writeSamples(file: File, record: JSONObject) {
        file.writeText(record.toString(2), Charsets.UTF_8)
    }

    private fun awaitTag(tag: String) = compose.waitUntil(WAIT_TIMEOUT_MS) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private suspend fun awaitStateWithCompose(trace: S329StreamFrameTrace, prefixIndex: Int): Long {
        compose.waitUntil(SAMPLE_TIMEOUT_MS) { trace.stateSignalReady(prefixIndex) || trace.failureReady() }
        return trace.awaitState(prefixIndex)
    }

    private suspend fun awaitPresentedWithCompose(trace: S329StreamFrameTrace, prefixIndex: Int): S329UpdateFrame {
        compose.waitUntil(SAMPLE_TIMEOUT_MS) { trace.presentationSignalReady(prefixIndex) || trace.failureReady() }
        return trace.awaitPresented(prefixIndex)
    }

    private fun safeFailureCode(failure: Throwable): String {
        val message = failure.message.orEmpty()
        val candidate = message.substringAfterLast("_CODE_", message).substringBefore("_AT_").substringBefore("|")
        return SAFE_FAILURE_CODE.find(candidate)?.value ?: "S329_UNCLASSIFIED_FAILURE"
    }

    private fun failureLocation(failure: Throwable): String {
        SAFE_SOURCE_LINE.find(failure.message.orEmpty())?.value?.let { return it }
        return failure.stackTrace.firstOrNull { it.fileName?.startsWith("S329Stream") == true }
            ?.let { "${it.fileName}:${it.lineNumber}" }
            ?: "S329StreamUpdatesDeviceTest.kt:301"
    }

    private fun currentFailureLocation(): String = Throwable().stackTrace.firstOrNull { it.fileName?.startsWith("S329Stream") == true }
        ?.let { "${it.fileName}:${it.lineNumber}" }
        ?: "S329StreamUpdatesDeviceTest.kt:357"

    private fun confirmVisiblePrefix(
        controller: ChatWorkspaceController,
        trace: S329StreamFrameTrace,
        prefixIndex: Int,
        expected: String,
    ) {
        lateinit var blockTag: String
        compose.waitUntil(SAMPLE_TIMEOUT_MS) {
            val assistant = controller.state.value.conversation.messages.singleOrNull { it.role == "assistant" }
            val body = assistant?.blocks?.singleOrNull { it.kind == ChatBlockKind.CONTENT }
            if (body?.text != expected) return@waitUntil false
            blockTag = "chat-block-toggle-${body.id}"
            val nodes = compose.onAllNodesWithTag(blockTag).fetchSemanticsNodes()
            nodes.size == 1 && nodes.single().config[SemanticsProperties.Text].any { it.text == expected }
        }
        trace.confirmPresented(prefixIndex, System.nanoTime())
    }

    private fun assertFinalBodyVisible(blockId: String) {
        val tag = "chat-block-toggle-$blockId"
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).assertIsDisplayed().assertTextEquals(FINAL_TEXT)
    }

    private companion object {
        const val TAG = "S329StreamUpdates"
        const val ISOLATED_PACKAGE = "com.deepstudent.app.s2device"
        const val OUTPUT_NAME = "s329-stream.json"
        const val WARMUP_COUNT = 3
        const val ITERATION_COUNT = 30
        const val CHUNK_WIDTH_BYTES = 7
        const val MODEL = "fixture-s329"
        const val PROMPT = "fixed synthetic stream update"
        const val FINAL_TEXT = "星河河"
        const val WAIT_TIMEOUT_MS = 30_000L
        const val SAMPLE_TIMEOUT_MS = 60_000L
        const val SIGNAL_AWAIT_TIMEOUT_MS = 1_000L
        const val CLEANUP_TIMEOUT_MS = 5_000L
        const val POLL_INTERVAL_MS = 25L
        val SAFE_FAILURE_CODE = Regex("S329_[A-Z0-9_]+")
        val SAFE_SOURCE_LINE = Regex("S329Stream(?:UpdatesDeviceTest|FrameTrace|Loopback)\\.kt:\\d+")
        const val NANOS_PER_MILLI = 1_000_000L

        fun elapsedMs(start: Long): Long = (System.nanoTime() - start).coerceAtLeast(0L) / NANOS_PER_MILLI
    }
}
