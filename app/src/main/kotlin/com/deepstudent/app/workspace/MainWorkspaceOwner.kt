package com.deepstudent.app.workspace

import android.content.Context
import com.deepstudent.app.BuildConfig
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatSessionListPort
import com.deepstudent.features.chat.api.ChatStreams
import com.deepstudent.features.documents.data.AndroidPdfPages
import com.deepstudent.features.notes.api.Notes
import com.deepstudent.features.workspace.api.OpenPanel
import com.deepstudent.features.workspace.api.PanelHost
import com.deepstudent.features.workspace.api.PanelKey
import com.deepstudent.features.workspace.api.PanelSaveContext
import com.deepstudent.features.workspace.api.PanelSaveResult
import com.deepstudent.features.workspace.api.ResourceKey
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import com.deepstudent.features.workspace.api.WorkspaceStatus
import com.deepstudent.features.workspace.backend.application.PanelHostRegistry
import com.deepstudent.features.workspace.backend.application.WorkspaceSession
import com.deepstudent.features.workspace.data.AtomicWorkspaceStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** App-process composition; consumers receive only their typed ports. */
internal class MainWorkspaceOwner {
    private val mutex = Mutex()
    private var ports: WorkspacePorts? = null

    suspend fun open(
        context: Context,
        notes: Notes,
        chat: ChatStreams,
        tools: WorkspaceToolPorts = WorkspaceToolPorts(),
        conversations: ChatConversationPorts? = null,
        sessions: ChatSessionListPort? = null,
    ): WorkspacePorts = mutex.withLock {
        ports ?: createWorkspacePorts(context, notes, chat, tools, conversations, sessions).also { ports = it }
    }
}

internal suspend fun createWorkspacePorts(
    context: Context,
    notes: Notes,
    chat: ChatStreams,
    tools: WorkspaceToolPorts = WorkspaceToolPorts(),
    conversations: ChatConversationPorts? = null,
    sessions: ChatSessionListPort? = null,
): WorkspacePorts {
    val store = AtomicWorkspaceStore(File(context.filesDir, "local/workspace"))
    val chatDebugEnabled = chatDebugNavigationEnabled(
        BuildConfig.DEBUG,
        BuildConfig.S329_ISOLATED_DEBUG_NAVIGATION,
        conversations,
    )
    val registry = PanelHostRegistry(
        listOf(
            NotesPanelAdapter(notes),
            ReadOnlyPanelAdapter(WorkspacePanelKeys.Pdf, "PDF", "pdf"),
            ChatPanelAdapter(),
            ReadOnlyPanelAdapter(WorkspacePanelKeys.Browser, "浏览器", "browser-url"),
            ReadOnlyPanelAdapter(PanelKey.parse("content"), "内容", "content"),
            ReadOnlyPanelAdapter(WorkspaceSharingPanelKey, "文件共享", "file-sharing"),
            ReadOnlyPanelAdapter(PanelKey.parse("terminal"), "终端", "terminal"),
            ReadOnlyPanelAdapter(PanelKey.parse("environments"), "环境安装", "environments"),
            ReadOnlyPanelAdapter(PanelKey.parse("shizuku"), "Shizuku", "shizuku"),
            ReadOnlyPanelAdapter(PanelKey.parse("shell-console"), "命令执行", "shell-console"),
            ReadOnlyPanelAdapter(PanelKey.parse("approvals"), "执行审批", "approvals"),
            ReadOnlyPanelAdapter(PanelKey.parse("sync"), "同步配置", "sync"),
            ReadOnlyPanelAdapter(PanelKey.parse("backup-preview"), "备份检查", "backup-preview"),
            ReadOnlyPanelAdapter(PanelKey.parse("note-import"), "流式导入", "note-import"),
            ReadOnlyPanelAdapter(PanelKey.parse("background-power"), "后台与电池", "background-power"),
            ReadOnlyPanelAdapter(PanelKey.parse("schedules"), "计划与提醒", "schedules"),
            ReadOnlyPanelAdapter(PanelKey.parse("workflows"), "工作流", "workflows"),
        ) + playgroundHosts(tools) + chatDebugHosts(chatDebugEnabled),
    )
    val session = WorkspaceSession(registry, store, store, logger = AndroidOperationLogger)
    session.restore()
    check(session.state.value.status == WorkspaceStatus.Ready) { "workspace restore unavailable" }
    if (!tools.hasPlayground()) removeRestoredPlayground(session)
    if (!chatDebugEnabled) removeRestoredChatDebugPanel(session)
    if (session.state.value.layout.panels.isEmpty()) session.open(OpenPanel(WorkspacePanelKeys.Notes))
    val bindings = PanelDraftBindings(session)
    val baseWorkspace = DraftAwareWorkspace(session, bindings)
    lateinit var ports: WorkspacePorts
    val workspace = if (chatDebugEnabled) {
        ChatDebugNavigationWorkspace(baseWorkspace) { panelId -> ports.releaseChatPanel(panelId) }
    } else {
        baseWorkspace
    }
    ports = WorkspacePorts(
        workspace,
        notes,
        chat,
        AndroidPdfPages(context.contentResolver),
        bindings,
        tools = tools,
    )
    ports.chatPorts = if (conversations == null) null else WorkspaceChatPorts(conversations, sessions)
    return ports
}

/** The chat panel keeps its legacy `chat-task` resource and the formal `chat-session` resource. */
private class ChatPanelAdapter : PanelHost {
    override val key: PanelKey = WorkspacePanelKeys.Chat
    override val title: String = "聊天"

    override fun accepts(resource: ResourceKey?): Boolean =
        resource == null || resource.type == "chat-task" || resource.type == "chat-session"

    override suspend fun save(context: PanelSaveContext): PanelSaveResult = PanelSaveResult.NoChanges
}
