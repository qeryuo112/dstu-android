package com.deepstudent.app.terminal

import android.content.ContextWrapper
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.workspace.FourPanelWorkspace
import com.deepstudent.app.workspace.WorkspaceTestPorts
import com.deepstudent.design.DstuTheme
import com.deepstudent.features.terminal.api.TerminalPhase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class S326TerminalHandoffDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test(timeout = 120_000)
    fun workbenchButtonHandsOffTheExactLivePty(): Unit = runBlocking {
        val context = instrumentation.targetContext
        val root = File(context.cacheDir, "s326-terminal-${System.nanoTime()}")
        val sandbox = object : ContextWrapper(context) {
            override fun getFilesDir(): File = root
        }
        val resources = MainTerminalResources.open(sandbox)
        val notes = WorkspaceTestPorts(context, root)
        try {
            val owner = MainAgentTerminalSessions(resources.sessions)
            val humanId = owner.open()
            val id = owner.openForAgent("chat-a", "handoff")
            val snapshot = requireNotNull(owner.observe(id))
            assertEquals(TerminalPhase.RUNNING, owner.screenForAgent("chat-a", id)?.phase)
            val ports = notes.open(terminal = owner)
            compose.setContent {
                DstuTheme {
                    Surface(Modifier.fillMaxSize()) {
                        FourPanelWorkspace(ports)
                    }
                }
            }
            awaitTag("workspace-open-terminal")
            compose.onNodeWithTag("workspace-open-terminal").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
            awaitTag("terminal-input")
            compose.onNodeWithText("会话 1").assertIsSelected()
            val handoff = "terminal-take-over-${id.value}"
            val button = compose.onNodeWithTag(handoff).assertIsDisplayed()
            compose.onNodeWithText("接管终端 handoff").assertExists()
            button.performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag(handoff).fetchSemanticsNodes().isEmpty() }
            assertNull(owner.screenForAgent("chat-a", id))
            assertFalse(owner.closeForAgent("chat-a", id))
            assertNotNull(owner.observe(humanId))

            compose.onNodeWithText("会话 2").performClick().assertIsSelected()
            awaitTag("terminal-input")
            compose.onNodeWithTag("terminal-input").performTextInput("printf '%s%s\\n' S326_ OK")
            compose.onNodeWithContentDescription("发送").performClick()
            // S326_OK is not contiguous in the typed command, so neither echo nor input proves the assertion.
            compose.waitUntil(15_000) {
                compose.onAllNodesWithContentDescription("S326_OK", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertSame(snapshot, owner.observe(id))
            assertTrue(snapshot.value.screen.lines.any { row -> row.joinToString("") { it.text }.contains("S326_OK") })
            assertEquals(listOf(humanId, id), owner.sessions.value.map { it.id })
            assertEquals(TerminalPhase.RUNNING, snapshot.value.phase)
            instrumentation.sendStatus(2, Bundle().apply { putString("stage", "s326.terminal.exact-pty-handoff") })
        } finally {
            resources.shutdown()
            notes.close()
            root.deleteRecursively()
        }
    }

    private fun awaitTag(tag: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }
}
