package com.deepstudent.app.workspace

import android.content.res.Configuration
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.editor.EditorTestHost
import com.deepstudent.app.runtime.tools.S318FormalUsage
import com.deepstudent.app.runtime.tools.S318LoopFrames
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.app.runtime.tools.s318WithUsage
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.TaskCursor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * S3.27 formal chat entry: the workspace chat surface sends a real generation, shows only this
 * task's ticket across an Activity recreation or a real rotation and allows it exactly once.
 */
@RunWith(AndroidJUnit4::class)
class S327FormalChatUiApprovalDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val host = EditorTestHost()
    private val chatInput by lazy { S327ChatInput(compose, host) }
    private lateinit var app: DstuApplication

    @Before fun requireIsolatedApp() {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        app = DstuApplication.from(context)
        assertEquals("com.deepstudent.app.s2device", app.packageName)
    }

    @After fun close() = host.close()

    @Test fun chatSurfaceSendsApprovesOnceAndKeepsTheTicketAcrossRecreate() = runBlocking {
        val requests = AtomicInteger()
        val peer = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (requests.getAndIncrement()) {
                    0 -> s318Sse(s318WithUsage(singleCall(), 6, 2))
                    1 -> s318Sse(s318WithUsage(S318LoopFrames.stop(), 10, 3))
                    else -> MockResponse().setResponseCode(500)
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        try {
            val ports = app.workspace()
            host.start()
            await("workspace-open-chat")
            compose.onNodeWithTag("workspace-open-chat").performScrollTo().performClick()
            await("native-workspace")
            runCatching { compose.onNodeWithTag("workspace-tab-chat").performScrollTo().performClick() }
            await("chat-surface")
            compose.onNodeWithTag("chat-new-session").performClick()
            compose.onNodeWithTag("chat-model-settings-toggle").assertIsDisplayed().performClick()
            chatInput.awaitExpandedModelSettings(60_000)
            val tools = compose.onNodeWithTag("chat-target-0-tools").performScrollTo()
            if (tools.fetchSemanticsNode().config[SemanticsProperties.ToggleableState] == ToggleableState.Off) {
                tools.performClick()
            }
            tools.assertIsOn()
            chatInput.replaceTextAfterScroll("chat-target-0-base-url", "http://127.0.0.1:${peer.port}/v1")
            chatInput.replaceTextAfterScroll("chat-target-0-model", "fixture-s327")
            chatInput.replaceTextAfterScroll("chat-target-0-window", "32768")
            compose.onNodeWithTag("chat-prompt").assertIsDisplayed().assertIsEnabled()
            chatInput.replaceTextAfterScroll("chat-prompt", "请调用工具")
            compose.onNodeWithTag("chat-send").assertIsDisplayed().assertIsEnabled().performClick()

            val controller = awaitSubmittedTask(ports)
            val taskId = checkNotNull(controller.state.value.conversation.taskId)
            val sessionId = checkNotNull(controller.state.value.conversation.sessionId)
            assertAdvertisedTool(peer)
            awaitTicket(taskId, sessionId, requests, controller)
            assertEquals(1, compose.onAllNodesWithTag("chat-ticket").fetchSemanticsNodes().size)
            val ticket = app.runtime().capabilities.pending().first().single().address
            assertEquals("only this task's ticket is shown", listOf(ticket), controller.state.value.approvals.tickets.map { it.address })
            val owner = RuntimeTaskGeneration(taskId, checkNotNull(app.runtime().controller.snapshot(taskId)).ownership.generation)
            assertEquals(owner, ticket.task)
            assertTrue("no authorization before approval", authorizedIds(owner).isEmpty())
            assertTrue("no successful tool result before approval", successfulToolBlocks(sessionId).isEmpty())

            compose.onNodeWithTag("chat-approval-allow").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("chat-approval-deny").assertIsDisplayed().assertIsEnabled()
            changeActivityBeforeApproval()
            await("native-workspace")
            runCatching { compose.onNodeWithTag("workspace-tab-chat").performScrollTo().performClick() }
            await("chat-surface")
            awaitTicket(taskId, sessionId, requests, controller)
            assertEquals(1, compose.onAllNodesWithTag("chat-ticket").fetchSemanticsNodes().size)
            assertEquals(listOf(ticket), controller.state.value.approvals.tickets.map { it.address })
            assertEquals(listOf(ticket), app.runtime().capabilities.pending().first().map { it.address })
            assertEquals(RuntimeState.WAITING_APPROVAL, app.runtime().controller.snapshot(taskId)?.state)
            assertTrue("recreation must not authorize the tool", authorizedIds(owner).isEmpty())
            assertTrue("recreation must not execute the tool", successfulToolBlocks(sessionId).isEmpty())

            compose.onNodeWithTag("chat-prompt").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("chat-stop").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("chat-approval-deny").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("chat-approval-allow").assertIsDisplayed().assertIsEnabled().performClick()
            val terminal = withTimeout(120_000) {
                var snapshot = app.runtime().controller.snapshot(taskId)
                while (snapshot?.state?.terminal != true) {
                    delay(100)
                    snapshot = app.runtime().controller.snapshot(taskId)
                }
                checkNotNull(snapshot)
            }
            assertEquals(RuntimeState.COMPLETED, terminal.state)
            val settled = RuntimeTaskGeneration(taskId, terminal.ownership.generation)
            assertEquals(listOf(RuntimeApprovalState.APPROVED), approvals(settled))
            assertEquals("exactly one authorized call", 1, authorizedIds(settled).size)
            val blocks = successfulToolBlocks(sessionId)
            assertEquals(1, blocks.size)
            assertEquals(TOOL, blocks.single().second)
            assertEquals(2, requests.get())
            assertEquals(listOf(S318FormalUsage(16, 5, 21, "api", "success")), receipts(taskId))
            assertEquals(listOf("success"), factStates(settled, sessionId))
        } finally {
            runCatching { peer.shutdown() }
        }
    }

    private fun assertAdvertisedTool(peer: MockWebServer) {
        val request = checkNotNull(peer.takeRequest(10, TimeUnit.SECONDS)) { "missing initial model request" }
        assertEquals("POST", request.method)
        assertEquals("/v1/chat/completions", request.path)
        val body = JsonValue.parseObject(request.body.readUtf8())
        assertTrue("wrong selected model", body["model"] == JsonValue.text("fixture-s327"))
        val declarations = (body["tools"] as? JsonValue.Array)?.values.orEmpty()
        assertTrue(
            "the initial request must advertise the approved fixture tool capability",
            declarations.any { declaration ->
                val function = (declaration as? JsonValue.Object)?.get("function") as? JsonValue.Object
                function?.get("name") == JsonValue.text(TOOL)
            },
        )
    }

    /** External display rotation is opt-in for the device replay; never changes system settings here. */
    private suspend fun changeActivityBeforeApproval() {
        val before = host.activity
        val mode = InstrumentationRegistry.getArguments().getString("s327Rotation")
        val expected = when (mode) {
            null -> {
                instrumentation.runOnMainSync { before.recreate() }
                null
            }

            "external" -> {
                val origin = before.resources.configuration.orientation
                val target = when (origin) {
                    Configuration.ORIENTATION_PORTRAIT -> Configuration.ORIENTATION_LANDSCAPE
                    Configuration.ORIENTATION_LANDSCAPE -> Configuration.ORIENTATION_PORTRAIT
                    else -> error("invalid initial orientation")
                }
                Log.i("S327Rotation", "stage=await_rotation from=$origin to=$target")
                target
            }

            else -> error("unknown S3.27 rotation mode")
        }
        withTimeout(45_000) {
            do {
                val current = host.activity
                if (current !== before && (expected == null || current.resources.configuration.orientation == expected)) break
                delay(100)
            } while (true)
        }
        if (expected != null) {
            val configuration = host.activity.resources.configuration
            Log.i(
                "S327Rotation",
                "stage=rotation_observed orientation=$expected widthDp=${configuration.screenWidthDp} heightDp=${configuration.screenHeightDp}",
            )
        }
    }

    /** Waits for the real submission and reports the exact UI state when no task was created. */
    private suspend fun awaitSubmittedTask(ports: WorkspacePorts): ChatWorkspaceController {
        var controller = chatController(ports)
        var waited = 0L
        while ((controller == null || controller.state.value.conversation.taskId == null) && waited < 30_000) {
            delay(100)
            waited += 100
            controller = chatController(ports)
        }
        val state = controller?.state?.value
        if (controller == null || state?.conversation?.taskId == null) {
            val shown = listOf("chat-error", "chat-terminal", "chat-read-only")
                .filter { compose.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }
            throw AssertionError(
                "no submitted task after ${waited}ms: errorCode=${state?.errorCode} session=${state?.conversation?.sessionId} " +
                    "readOnly=${state?.conversation?.readOnly} promptLength=${state?.composer?.prompt?.length} " +
                    "targets=${state?.composer?.targets?.map {
                        "${it.vendor.providerType}/${it.vendor.protocol}/${it.vendor.authMode} " +
                            "${it.vendor.baseUrl} model=${it.profile.model} window=${it.profile.window} config=${it.profile.configId}"
                    }} " +
                    "visible=$shown",
            )
        }
        return controller
    }

    private fun chatController(ports: WorkspacePorts) = ports.workspace.state.value.layout.panels
        .firstOrNull { it.key == WorkspacePanelKeys.Chat }
        ?.let { panel -> ports.chatController(panel.id, ports.chatDrafts(panel.id)) }

    /**
     * Waits for the chat approval card and, on timeout, reports fixed privacy-safe facts only:
     * UI state, runtime task state, request count, pending ticket counts and stored block statuses.
     */
    private suspend fun awaitTicket(
        taskId: com.deepstudent.core.common.id.TaskId,
        sessionId: String,
        requests: AtomicInteger,
        controller: ChatWorkspaceController,
    ) {
        var waited = 0L
        while (compose.onAllNodesWithTag("chat-ticket").fetchSemanticsNodes().isEmpty() && waited < 60_000) {
            delay(200)
            waited += 200
        }
        if (compose.onAllNodesWithTag("chat-ticket").fetchSemanticsNodes().isNotEmpty()) return
        val state = controller.state.value
        val runtime = app.runtime()
        val task = runtime.controller.snapshot(taskId)
        val pending = runtime.capabilities.pending().first()
        val mine = pending.count { it.address.task.taskId == taskId }
        val history = runCatching { checkNotNull(app.workspace().conversations).history.snapshot(sessionId)?.conversation }.getOrNull()
        val blocks = history?.blocks.orEmpty().map { block ->
            "${block.type}:${block.status}:${block.details.toolName ?: "-"}:${block.details.error ?: "-"}"
        }
        val variants = history?.messages.orEmpty().flatMap { it.variantItems().orEmpty() }.map { variant ->
            "${variant.id}:${variant.status}:${variant.modelId}:${variant.configId}:${variant.error}"
        }
        throw AssertionError(
            "no chat-ticket after ${waited}ms: uiTickets=${state.approvals.tickets.size} uiFeedback=${state.approvals.feedbackCode} " +
                "running=${state.conversation.running} terminal=${state.conversation.terminal} errorCode=${state.errorCode} " +
                "taskState=${task?.state} taskKind=${task?.kind} taskError=${task?.execution?.error?.code} " +
                "peerRequests=${requests.get()} pendingTotal=${pending.size} pendingForTask=$mine " +
                "blocks=$blocks variants=$variants",
        )
    }

    private suspend fun authorizedIds(owner: RuntimeTaskGeneration): List<String> = app.runtime().ledger
        .audit(owner, TaskCursor.ZERO, 50).filter { it.code.value == "authorized" }.map { it.id.value }

    private suspend fun approvals(owner: RuntimeTaskGeneration): List<RuntimeApprovalState> =
        app.runtime().ledger.approvals(owner, null, 20).map { it.state }

    private suspend fun successfulToolBlocks(sessionId: String): List<Pair<String, String?>> {
        val conversation = checkNotNull(checkNotNull(app.workspace().conversations).history.snapshot(sessionId)).conversation
        return conversation.blocks.filter { it.type == "mcp_tool" && it.status == "success" }
            .map { it.id to it.details.toolName }
    }

    private suspend fun receipts(taskId: com.deepstudent.core.common.id.TaskId): List<S318FormalUsage> =
        app.storage().chatUsageDatabase().query(
            "SELECT prompt_tokens,completion_tokens,total_tokens,token_source,status FROM llm_usage_logs WHERE run_id=?",
            listOf(SqlValue.Text(taskId.value)),
        ) { S318FormalUsage(it.long(0), it.long(1), it.long(2), it.text(3), it.text(4)) }

    private suspend fun factStates(owner: RuntimeTaskGeneration, sessionId: String): List<String> = app.storage().chatDatabase().query(
        "SELECT state FROM __android_chat_turn_facts WHERE task_id=? AND generation=? AND session_id=?",
        listOf(SqlValue.Text(owner.taskId.value), SqlValue.Integer(owner.generation), SqlValue.Text(sessionId)),
    ) { it.text(0) }

    private fun await(tag: String) = compose.waitUntil(60_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private companion object {
        const val TOOL = "builtin-script_add"

        fun singleCall() = listOf(
            """{"choices":[{"delta":{"content":"adding"}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-A","type":"function","function":{"name":"$TOOL","arguments":"{\"a\":1,\"b\":2}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
    }
}
