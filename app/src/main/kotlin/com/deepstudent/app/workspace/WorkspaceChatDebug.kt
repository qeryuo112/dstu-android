package com.deepstudent.app.workspace

import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.workspace.api.CloseDecision
import com.deepstudent.features.workspace.api.CloseResult
import com.deepstudent.features.workspace.api.OpenPanel
import com.deepstudent.features.workspace.api.PanelHost
import com.deepstudent.features.workspace.api.PanelId
import com.deepstudent.features.workspace.api.PanelInstance
import com.deepstudent.features.workspace.api.PanelKey
import com.deepstudent.features.workspace.api.PanelSaveContext
import com.deepstudent.features.workspace.api.PanelSaveResult
import com.deepstudent.features.workspace.api.ResourceKey
import com.deepstudent.features.workspace.api.Workspace
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import com.deepstudent.features.workspace.api.WorkspaceState
import com.deepstudent.features.workspace.ui.PanelLauncher
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

internal val chatDebugPanelKey: PanelKey = PanelKey.parse("chat-v2-test")
internal const val CHAT_DEBUG_TITLE = "Chat V2 Test"
internal const val CHAT_DEBUG_ROUTE = "debug/chat"

internal fun chatDebugNavigationEnabled(debugBuild: Boolean, isolatedBuild: Boolean, conversations: ChatConversationPorts?): Boolean =
    debugBuild && isolatedBuild && conversations != null

internal fun chatDebugLauncher(ports: WorkspacePorts): List<PanelLauncher> =
    if (ports.chatDebugEnabled) listOf(PanelLauncher(chatDebugPanelKey, CHAT_DEBUG_TITLE)) else emptyList()

internal fun chatDebugHosts(enabled: Boolean): List<PanelHost> = if (enabled) listOf(ChatDebugPanelHost) else emptyList()

internal suspend fun removeRestoredChatDebugPanel(workspace: Workspace) {
    val restored = workspace.state.value.layout.panels.filter { it.key == chatDebugPanelKey }
    for (panel in restored) workspace.close(panel.id)
}

internal fun chatDebugContent(ports: WorkspacePorts): Map<PanelKey, NativePanelContent> = if (ports.chatDebugEnabled) {
    mapOf(chatDebugPanelKey to { panel, active -> WorkspaceChatDebugEntry(ports, panel, active) })
} else {
    emptyMap()
}

internal class ChatDebugNavigationWorkspace(private val delegate: Workspace, private val onClosed: (PanelId) -> Unit) :
    Workspace by delegate {
    private val callers = ConcurrentHashMap<PanelId, PanelId>()
    override val state: StateFlow<WorkspaceState> get() = delegate.state

    override suspend fun open(command: OpenPanel): PanelInstance {
        val active = delegate.state.value.layout.activePanel()
        val caller = active?.id?.takeUnless { active.key == chatDebugPanelKey }
        val opened = delegate.open(command)
        if (command.key == chatDebugPanelKey && caller != null && caller != opened.id) callers[opened.id] = caller
        return opened
    }

    override suspend fun focus(panelId: PanelId) {
        val current = delegate.state.value
        val panel = current.layout.panel(panelId)
        val active = current.layout.activePanel()
        if (panel?.key == chatDebugPanelKey && active?.id != panelId && active != null) callers[panelId] = active.id
        delegate.focus(panelId)
    }

    override suspend fun close(panelId: PanelId): CloseResult {
        val panel = delegate.state.value.layout.panel(panelId)
        if (panel?.key != chatDebugPanelKey) {
            val result = delegate.close(panelId)
            if (result == CloseResult.Closed) callers.entries.removeIf { it.key == panelId || it.value == panelId }
            return result
        }
        val returnToCaller = delegate.state.value.layout.activePanel()?.id == panelId
        val result = delegate.close(panelId)
        return if (result == CloseResult.Closed) finishDebugClose(panelId, returnToCaller) else result
    }

    override suspend fun resolveClose(decision: CloseDecision): CloseResult {
        val pending = delegate.state.value.pendingClose
        val returnToCaller = pending?.let { delegate.state.value.layout.activePanel()?.id == it.panelId } == true
        val result = delegate.resolveClose(decision)
        if (result == CloseResult.Closed && pending?.panelKey == chatDebugPanelKey) {
            return finishDebugClose(pending.panelId, returnToCaller)
        }
        return result
    }

    private suspend fun finishDebugClose(panelId: PanelId, returnToCaller: Boolean): CloseResult {
        val caller = callers.remove(panelId)
        callers.entries.removeIf { it.value == panelId }
        onClosed(panelId)
        if (!returnToCaller) return CloseResult.Closed
        val layout = delegate.state.value.layout
        val destination = caller?.let(layout::panel)
            ?: layout.panels.firstOrNull { it.key == WorkspacePanelKeys.Notes }
        if (destination == null) delegate.open(OpenPanel(WorkspacePanelKeys.Notes)) else delegate.focus(destination.id)
        return CloseResult.Closed
    }
}

private object ChatDebugPanelHost : PanelHost {
    override val key: PanelKey = chatDebugPanelKey
    override val title: String = CHAT_DEBUG_TITLE

    override fun accepts(resource: ResourceKey?): Boolean = resource == null || resource.type == "chat-v2-test"

    override suspend fun save(context: PanelSaveContext): PanelSaveResult = PanelSaveResult.NoChanges
}
