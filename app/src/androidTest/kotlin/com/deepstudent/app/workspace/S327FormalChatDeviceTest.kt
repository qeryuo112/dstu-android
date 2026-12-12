package com.deepstudent.app.workspace

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.editor.EditorTestHost
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress

/**
 * S3.27 formal entry: the real workspace opens the chat surface, sends one loopback turn through
 * the real conversation ports and keeps the same session after returning to the caller panel.
 * The loopback peer follows the S318 controlled path; no formal network policy changes.
 */
@RunWith(AndroidJUnit4::class)
class S327FormalChatDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val host = EditorTestHost()
    private val chatInput by lazy { S327ChatInput(compose, host) }
    private lateinit var app: DstuApplication

    @Before fun requireIsolatedApp() {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        app = context.applicationContext as DstuApplication
        assertEquals("com.deepstudent.app.s2device", app.packageName)
    }

    @After fun close() = host.close()

    @Test fun formalWorkspaceSendsOneTurnAndKeepsTheSessionAfterBack() = runBlocking {
        val peer = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = s318Sse(
                    listOf(
                        """{"choices":[{"delta":{"content":"正式回复"}}]}""",
                        """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                        "[DONE]",
                    ),
                )
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        try {
            val ports = app.workspace()
            host.start()
            await("workspace-open-chat")
            compose.onNodeWithTag("workspace-open-chat").assertTextContains("新会话")
            compose.onNodeWithTag("workspace-open-chat").performScrollTo().performClick()
            await("native-workspace")
            runCatching { compose.onNodeWithTag("workspace-tab-chat").performScrollTo().performClick() }
            await("chat-surface")
            compose.onNodeWithTag("chat-new-session").performClick()
            compose.onNodeWithTag("chat-model-settings-toggle").performScrollTo().performClick()
            chatInput.awaitExpandedModelSettings(30_000)
            val tools = compose.onNodeWithTag("chat-target-0-tools").performScrollTo()
            if (tools.fetchSemanticsNode().config[SemanticsProperties.ToggleableState] == ToggleableState.On) {
                tools.performClick()
            }
            tools.assertIsOff()
            chatInput.replaceTextAfterScroll("chat-target-0-base-url", "http://127.0.0.1:${peer.port}/v1")
            chatInput.replaceTextAfterScroll("chat-target-0-model", "fixture-s327")
            chatInput.replaceTextAfterScroll("chat-target-0-window", "32768")
            chatInput.replaceTextAfterScroll("chat-prompt", "你好")
            compose.onNodeWithTag("chat-send").performScrollTo().performClick()

            val sessionId = withTimeout(60_000) {
                var id: String? = null
                while (id == null) {
                    id = ports.workspace.state.value.layout.panels
                        .firstOrNull { it.key == WorkspacePanelKeys.Chat }?.resource?.id
                    if (id == null) delay(50)
                }
                id
            }
            val history = withTimeout(120_000) {
                var loaded = checkNotNull(ports.conversations).history.snapshot(sessionId)?.conversation
                while (loaded == null || loaded.messages.none { it.role == "assistant" }) {
                    delay(100)
                    loaded = checkNotNull(ports.conversations).history.snapshot(sessionId)?.conversation
                }
                loaded
            }
            assertEquals(1, history.messages.count { it.role == "user" })
            assertEquals(1, history.messages.count { it.role == "assistant" })

            compose.onNodeWithTag("chat-back").performClick()
            compose.waitUntil(20_000) {
                ports.workspace.state.value.layout.activePanel()?.key != WorkspacePanelKeys.Chat
            }
            compose.onNodeWithTag("workspace-tab-chat").performClick()
            compose.waitUntil(20_000) { ports.workspace.state.value.layout.activePanel()?.key == WorkspacePanelKeys.Chat }
            await("chat-surface")
            assertEquals(sessionId, ports.workspace.state.value.layout.panels.single { it.key == WorkspacePanelKeys.Chat }.resource?.id)
        } finally {
            runCatching { peer.shutdown() }
        }
    }

    private fun await(tag: String) = compose.waitUntil(30_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
}
