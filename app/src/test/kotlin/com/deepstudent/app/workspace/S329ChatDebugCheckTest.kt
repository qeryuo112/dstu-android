package com.deepstudent.app.workspace

import com.deepstudent.features.chat.ui.ChatModelTarget
import com.deepstudent.features.chat.ui.ChatProfileDraft
import com.deepstudent.features.chat.ui.ChatVendorDraft
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.features.workspace.api.CloseDecision
import com.deepstudent.features.workspace.api.CloseResult
import com.deepstudent.features.workspace.api.DraftWrite
import com.deepstudent.features.workspace.api.LayoutState
import com.deepstudent.features.workspace.api.OpenPanel
import com.deepstudent.features.workspace.api.PanelId
import com.deepstudent.features.workspace.api.PanelInstance
import com.deepstudent.features.workspace.api.PanelKey
import com.deepstudent.features.workspace.api.ResourceKey
import com.deepstudent.features.workspace.api.SaveOutcome
import com.deepstudent.features.workspace.api.Workspace
import com.deepstudent.features.workspace.api.WorkspaceMode
import com.deepstudent.features.workspace.api.WorkspaceState
import com.deepstudent.features.workspace.api.WorkspaceStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class S329ChatDebugCheckTest {
    @Test
    fun debugNavigationRequiresDebugBuildIsolationAndFormalChatPorts() {
        val conversations = S327FakePorts().conversations
        assertFalse(chatDebugNavigationEnabled(debugBuild = false, isolatedBuild = true, conversations = conversations))
        assertFalse(chatDebugNavigationEnabled(debugBuild = true, isolatedBuild = false, conversations = conversations))
        assertFalse(chatDebugNavigationEnabled(debugBuild = true, isolatedBuild = true, conversations = null))
        assertTrue(chatDebugNavigationEnabled(debugBuild = true, isolatedBuild = true, conversations = conversations))
    }

    @Test
    fun selfCheckRestoresPromptModelOptionsAndSessionPanelWithoutSubmitting() = runBlocking {
        val fake = S327FakePorts()
        val controller = preparedController(fake)
        controller.updatePrompt("保留的合成草稿")
        controller.toggleSessions()
        val before = controller.state.value

        val result = runChatDebugSelfCheck(controller)

        assertTrue(result.success)
        assertEquals("通过：输入、状态、模型选项与会话面板已恢复", result.message)
        assertEquals(before, controller.state.value)
        assertTrue(fake.submitted.isEmpty())
    }

    @Test
    fun selfCheckRefusesBusyControllerWithoutChangingStateOrSubmitting() = runBlocking {
        val fake = S327FakePorts()
        val controller = preparedController(fake)
        controller.updatePrompt("忙碌中的合成草稿")
        controller.send()
        val before = controller.state.value
        val submittedBefore = fake.submitted.size

        val result = runChatDebugSelfCheck(controller)

        assertFalse(result.success)
        assertEquals(before, controller.state.value)
        assertEquals(submittedBefore, fake.submitted.size)
    }

    @Test
    fun closingBackgroundDebugPanelDoesNotStealFocusOrReleaseAnotherPanel() = runBlocking {
        val workspace = S329DebugWorkspaceFake()
        val released = mutableListOf<PanelId>()
        val navigation = ChatDebugNavigationWorkspace(workspace) { released += it }

        val debug = navigation.open(OpenPanel(chatDebugPanelKey))
        val caller = navigation.open(OpenPanel(PanelKey.parse("llm-playground")))

        assertEquals(CloseResult.Closed, navigation.close(debug.id))
        assertEquals(caller.id, workspace.state.value.layout.activePanelId)
        assertEquals(listOf(debug.id), released)
        assertEquals(null, workspace.state.value.layout.panel(debug.id))
    }

    private fun preparedController(fake: S327FakePorts): ChatWorkspaceController {
        val controller = ChatWorkspaceController(fake.conversations, fake.sessions, fake.approvals)
        controller.startDraftSession()
        controller.ensureTarget()
        controller.updateTarget(
            0,
            ChatModelTarget(
                ChatVendorDraft(baseUrl = "https://offline.example.test/v1"),
                ChatProfileDraft(configId = "cfg_s329_debug", model = "original-model", window = "32768", tools = false),
            ),
        )
        return controller
    }
}

private class S329DebugWorkspaceFake : Workspace {
    private val notes = PanelInstance(PanelId.parse("notes-caller"), PanelKey.parse("notes"), null, "笔记")
    private val mutable = MutableStateFlow(
        WorkspaceState(
            WorkspaceStatus.Ready,
            LayoutState(panels = listOf(notes), activePanelId = notes.id),
        ),
    )
    private var nextId = 0

    override val state: StateFlow<WorkspaceState> = mutable

    override suspend fun restore() = Unit

    override suspend fun open(command: OpenPanel): PanelInstance {
        val existing = mutable.value.layout.panels.firstOrNull { it.key == command.key }
        if (existing != null) {
            focus(existing.id)
            return existing
        }
        val panel = PanelInstance(
            PanelId.parse("panel-${++nextId}"),
            command.key,
            command.resource,
            command.title ?: command.key.value,
        )
        val layout = mutable.value.layout.copy(
            panels = mutable.value.layout.panels + panel,
            activePanelId = panel.id,
        )
        mutable.value = mutable.value.copy(layout = layout)
        return panel
    }

    override suspend fun focus(panelId: PanelId) {
        check(mutable.value.layout.panel(panelId) != null)
        mutable.value = mutable.value.copy(layout = mutable.value.layout.copy(activePanelId = panelId))
    }

    override suspend fun loadDraft(panelId: PanelId) = null

    override suspend fun updateDraft(panelId: PanelId, bytes: ByteArray) = DraftWrite(1, 0)

    override suspend fun clearDraft(panelId: PanelId) = true

    override suspend fun updateResource(panelId: PanelId, resource: ResourceKey?) = Unit

    override suspend fun save(panelId: PanelId): SaveOutcome = SaveOutcome.NoChanges

    override suspend fun acknowledgeSaveUncertain(panelId: PanelId) = Unit

    override suspend fun close(panelId: PanelId): CloseResult {
        val current = mutable.value
        if (current.layout.panel(panelId) == null) return CloseResult.Cancelled
        val panels = current.layout.panels.filterNot { it.id == panelId }
        val active = if (current.layout.activePanelId == panelId) panels.firstOrNull()?.id else current.layout.activePanelId
        mutable.value = current.copy(layout = current.layout.copy(panels = panels, activePanelId = active))
        return CloseResult.Closed
    }

    override suspend fun resolveClose(decision: CloseDecision): CloseResult = CloseResult.Cancelled

    override fun cancelClose() = Unit

    override suspend fun setMode(mode: WorkspaceMode) {
        mutable.value = mutable.value.copy(layout = mutable.value.layout.copy(mode = mode))
    }
}
