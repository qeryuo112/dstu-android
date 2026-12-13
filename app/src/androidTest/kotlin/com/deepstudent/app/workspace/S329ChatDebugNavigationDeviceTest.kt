package com.deepstudent.app.workspace

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.BuildConfig
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.editor.EditorTestHost
import com.deepstudent.features.workspace.api.WorkspaceMode
import com.deepstudent.features.workspace.api.WorkspaceStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class S329ChatDebugNavigationDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private var host: EditorTestHost? = null

    @After
    fun closeHost() {
        host?.close()
        host = null
    }

    @Test(timeout = 180_000)
    fun debugChatSurvivesRecreationAndReturnsToCaller() {
        assertTrue("S329_DEBUG_BUILD_REQUIRED", BuildConfig.DEBUG)
        val context = instrumentation.targetContext
        assertEquals(ISOLATED_PACKAGE, context.packageName)
        val app = DstuApplication.from(context)
        assertEquals(ISOLATED_PACKAGE, app.packageName)

        val startedHost = EditorTestHost()
        host = startedHost
        startedHost.start()
        val ports = runBlocking { app.workspace() }
        compose.waitUntil(WAIT_MS) { ports.workspace.state.value.status == WorkspaceStatus.Ready }

        awaitTag(CHAT_LAUNCHER)
        awaitTag(PLAYGROUND_LAUNCHER)
        check(tagExists(DEBUG_LAUNCHER)) { "S329_DEBUG_LAUNCHER_MISSING" }
        compose.onNodeWithTag(DEBUG_LAUNCHER).assertTextEquals(DEBUG_TITLE)
        val launcherOrder = compose.onAllNodes(
            hasTestTag(DEBUG_LAUNCHER).or(hasTestTag(PLAYGROUND_LAUNCHER)),
        ).fetchSemanticsNodes(atLeastOneRootRequired = false).map {
            it.config[SemanticsProperties.TestTag]
        }
        assertEquals(listOf(DEBUG_LAUNCHER, PLAYGROUND_LAUNCHER), launcherOrder)

        awaitTag(NOTES_LAUNCHER)
        check(debugPanelCount(ports) == 0) { "S329_DEBUG_PANEL_PREEXISTING" }
        selectNotes(ports)
        val noteCaller = checkNotNull(ports.workspace.state.value.layout.activePanel())
        assertEquals(NOTES_KEY, noteCaller.key.value)
        compose.onNodeWithTag(NOTES_TAB).assertIsSelected()

        compose.onNodeWithTag(DEBUG_LAUNCHER).performScrollTo().performClick()
        awaitDebugChat(ports)
        var debugPanel = checkNotNull(ports.workspace.state.value.layout.activePanel())
        assertEquals(DEBUG_PANEL_KEY, debugPanel.key.value)
        assertEquals(DEBUG_TITLE, debugPanel.title)
        assertEquals(1, debugPanelCount(ports))
        compose.onNodeWithTag(DEBUG_ROUTE).assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText(DEBUG_TITLE).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithTag(CHAT_SURFACE).assertIsDisplayed()
        compose.onNodeWithTag(CHAT_PROMPT).assertIsDisplayed()
        compose.onNodeWithTag(DEBUG_STATUS).assertIsDisplayed()
        compose.onNodeWithTag(DEBUG_CHECK).assertExists()

        val controller = checkNotNull(ports.chatController(debugPanel.id, ports.chatDrafts(debugPanel.id))) {
            "S329_DEBUG_CHAT_CONTROLLER_MISSING"
        }
        compose.onNodeWithTag(CHAT_PROMPT).performTextClearance()
        compose.onNodeWithTag(CHAT_PROMPT).performTextInput(SYNTHETIC_DRAFT)
        compose.waitUntil(WAIT_MS) { controller.state.value.composer.prompt == SYNTHETIC_DRAFT }
        assertEditableText(SYNTHETIC_DRAFT)
        val draftBeforeCheck = controller.state.value.composer.prompt
        compose.onNodeWithTag(DEBUG_CHECK).performClick()
        compose.waitUntil(WAIT_MS) {
            runCatching { compose.onNodeWithTag(DEBUG_RESULT).assertTextEquals(DEBUG_SUCCESS_MESSAGE) }.isSuccess
        }
        compose.onNodeWithTag(DEBUG_RESULT).assertIsDisplayed()
        compose.onNodeWithTag(DEBUG_RESULT).assertTextEquals(DEBUG_SUCCESS_MESSAGE)
        assertEquals(draftBeforeCheck, controller.state.value.composer.prompt)

        val debugPanelId = debugPanel.id
        val firstActivity = startedHost.activity
        instrumentation.runOnMainSync { firstActivity.recreate() }
        compose.waitUntil(WAIT_MS) { startedHost.activity !== firstActivity }
        awaitDebugChat(ports)
        val widthDp = startedHost.activity.resources.configuration.screenWidthDp
        val expectedMode = if (widthDp >= TABLET_WIDTH_DP) WorkspaceMode.TabletPanels else WorkspaceMode.PhoneStack
        compose.waitUntil(WAIT_MS) {
            val state = ports.workspace.state.value
            state.status == WorkspaceStatus.Ready && state.layout.mode == expectedMode &&
                state.layout.activePanel()?.id == debugPanelId
        }
        debugPanel = checkNotNull(ports.workspace.state.value.layout.panel(debugPanelId))
        assertEquals(DEBUG_PANEL_KEY, debugPanel.key.value)
        assertEquals(debugPanelId, debugPanel.id)
        assertEquals(expectedMode, ports.workspace.state.value.layout.mode)
        assertEquals(draftBeforeCheck, controller.state.value.composer.prompt)
        compose.waitUntil(WAIT_MS) {
            runCatching { assertEditableText(draftBeforeCheck) }.isSuccess
        }
        compose.onNodeWithTag(DEBUG_STATUS).assertIsDisplayed()
        assertEditableText(draftBeforeCheck)
        compose.onNodeWithTag(DEBUG_BACK).performClick()
        compose.waitUntil(WAIT_MS) {
            val state = ports.workspace.state.value
            state.layout.activePanel()?.id == noteCaller.id && debugPanelCount(ports) == 0
        }
        assertEquals(NOTES_KEY, ports.workspace.state.value.layout.activePanel()?.key?.value)
        assertEquals(noteCaller.id, ports.workspace.state.value.layout.activePanel()?.id)
        assertEquals(0, debugPanelCount(ports))

        compose.onNodeWithTag(PLAYGROUND_LAUNCHER).performScrollTo().performClick()
        awaitTag(PLAYGROUND_ROUTE)
        awaitActive(ports, PLAYGROUND_KEY)
        val playgroundCaller = checkNotNull(ports.workspace.state.value.layout.activePanel())
        assertEquals(PLAYGROUND_KEY, playgroundCaller.key.value)
        compose.onNodeWithTag(PLAYGROUND_TAB).assertIsSelected()

        compose.onNodeWithTag(DEBUG_LAUNCHER).performScrollTo().performClick()
        awaitDebugChat(ports)
        assertEquals(1, debugPanelCount(ports))
        assertEquals(DEBUG_PANEL_KEY, ports.workspace.state.value.layout.activePanel()?.key?.value)
        instrumentation.runOnMainSync { startedHost.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(WAIT_MS) {
            val state = ports.workspace.state.value
            state.layout.activePanel()?.id == playgroundCaller.id && debugPanelCount(ports) == 0
        }
        val returned = checkNotNull(ports.workspace.state.value.layout.activePanel())
        assertEquals(PLAYGROUND_KEY, returned.key.value)
        assertEquals(playgroundCaller.id, returned.id)
        assertEquals(0, debugPanelCount(ports))
    }

    private fun selectNotes(ports: WorkspacePorts) {
        compose.onNodeWithTag(NOTES_LAUNCHER).performScrollTo().performClick()
        awaitActive(ports, NOTES_KEY)
        compose.onNodeWithTag(NOTES_TAB).performScrollTo().performClick()
        awaitActive(ports, NOTES_KEY)
    }

    private fun awaitDebugChat(ports: WorkspacePorts) {
        awaitActive(ports, DEBUG_PANEL_KEY)
        awaitTag(DEBUG_ROUTE)
        awaitTag(CHAT_SURFACE)
        awaitTag(CHAT_PROMPT)
        awaitTag(DEBUG_STATUS)
    }

    private fun awaitActive(ports: WorkspacePorts, key: String) {
        compose.waitUntil(WAIT_MS) {
            val state = ports.workspace.state.value
            state.status == WorkspaceStatus.Ready && state.layout.activePanel()?.key?.value == key
        }
    }

    private fun awaitTag(tag: String) {
        compose.waitUntil(WAIT_MS) { tagExists(tag) }
    }

    private fun assertEditableText(expected: String) {
        val actual = compose.onNodeWithTag(CHAT_PROMPT).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals(expected, actual)
    }

    private fun tagExists(tag: String): Boolean =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun debugPanelCount(ports: WorkspacePorts): Int =
        ports.workspace.state.value.layout.panels.count { it.key.value == DEBUG_PANEL_KEY }

    private companion object {
        const val ISOLATED_PACKAGE = "com.deepstudent.app.s2device"
        const val NOTES_KEY = "notes"
        const val NOTES_LAUNCHER = "workspace-open-notes"
        const val NOTES_TAB = "workspace-tab-notes"
        const val CHAT_LAUNCHER = "workspace-open-chat"
        const val PLAYGROUND_LAUNCHER = "workspace-open-llm-playground"
        const val PLAYGROUND_KEY = "llm-playground"
        const val PLAYGROUND_TAB = "workspace-tab-llm-playground"
        const val PLAYGROUND_ROUTE = "debug/models"
        const val DEBUG_LAUNCHER = "workspace-open-chat-v2-test"
        const val DEBUG_PANEL_KEY = "chat-v2-test"
        const val DEBUG_TITLE = "Chat V2 Test"
        const val DEBUG_ROUTE = "debug/chat"
        const val CHAT_SURFACE = "chat-surface"
        const val CHAT_PROMPT = "chat-prompt"
        const val DEBUG_STATUS = "chat-debug-status"
        const val DEBUG_CHECK = "chat-debug-check"
        const val DEBUG_RESULT = "chat-debug-result"
        const val DEBUG_SUCCESS_MESSAGE = "通过：输入、状态、模型选项与会话面板已恢复"
        const val DEBUG_BACK = "chat-debug-back"
        const val SYNTHETIC_DRAFT = "s329-nav-synthetic-draft"
        const val TABLET_WIDTH_DP = 840
        const val WAIT_MS = 30_000L
    }
}
