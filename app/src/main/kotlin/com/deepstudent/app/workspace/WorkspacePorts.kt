package com.deepstudent.app.workspace

import com.deepstudent.app.BuildConfig
import com.deepstudent.app.scheduling.automation.ui.AutomationWorkspacePort
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.app.storage.documents.WorkspaceDocumentPrivacy
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatPanelDrafts
import com.deepstudent.features.chat.api.ChatSessionListPort
import com.deepstudent.features.chat.api.ChatStreams
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.features.documents.api.PdfPages
import com.deepstudent.features.environments.api.EnvironmentManager
import com.deepstudent.features.notes.api.Notes
import com.deepstudent.features.terminal.api.TerminalSessions
import com.deepstudent.features.workspace.api.PanelId
import com.deepstudent.features.workspace.api.Workspace
import com.deepstudent.services.execution.api.ExecutionSystem
import com.deepstudent.services.runtime.api.CapabilityApprovals
import java.util.concurrent.ConcurrentHashMap

internal class WorkspacePorts(
    val workspace: Workspace,
    val notes: Notes,
    val chat: ChatStreams,
    val pdf: PdfPages,
    val drafts: PanelDraftBindings,
    val testLoopback: Boolean = false,
    val tools: WorkspaceToolPorts = WorkspaceToolPorts(),
) {
    /** Formal conversation ports; the composition root attaches them, legacy fixtures leave them absent. */
    var chatPorts: WorkspaceChatPorts? = null
    val conversations: ChatConversationPorts? get() = chatPorts?.conversations
    val sessions: ChatSessionListPort? get() = chatPorts?.sessions
    val chatDebugEnabled: Boolean
        get() = chatDebugNavigationEnabled(BuildConfig.DEBUG, BuildConfig.S329_ISOLATED_DEBUG_NAVIGATION, conversations)
    val terminal: TerminalSessions? get() = tools.terminal
    val environments: (suspend () -> EnvironmentManager)? get() = tools.environments
    val execution: (suspend () -> ExecutionSystem)? get() = tools.execution
    val sync: (suspend () -> com.deepstudent.features.sync.ui.SyncController)? get() = tools.sync

    private val chatDraftsByPanel = ConcurrentHashMap<PanelId, WorkspaceChatDrafts>()
    private val chatControllers = ConcurrentHashMap<PanelId, ChatWorkspaceController>()

    fun chatDrafts(panel: PanelId): WorkspaceChatDrafts = chatDraftsByPanel.computeIfAbsent(panel) {
        WorkspaceChatDrafts(workspace, it, chat, tools.files.chatImporter)
    }

    /** Process-scoped so rotation and panel switches never lose a submitted task handle. */
    fun chatController(panel: PanelId, drafts: ChatPanelDrafts): ChatWorkspaceController? {
        val conversationPorts = conversations ?: return null
        return chatControllers.computeIfAbsent(panel) {
            ChatWorkspaceController(conversationPorts, sessions, tools.runtime.approvals, drafts, AndroidOperationLogger)
        }
    }

    fun releaseChatPanel(panel: PanelId) {
        chatControllers.remove(panel)
        chatDraftsByPanel.remove(panel)
    }
}

/** The formal chat ports the panel needs; grouped so [WorkspacePorts] keeps a bounded constructor. */
internal class WorkspaceChatPorts(val conversations: ChatConversationPorts, val sessions: ChatSessionListPort?)

internal class WorkspaceFilePorts(
    val documents: WorkspaceDocumentPrivacy? = null,
    val chatImporter: com.deepstudent.features.chat.backend.attachment.ImportChatAttachment? = null,
) {
    companion object {
        fun create(context: android.content.Context, storage: com.deepstudent.app.storage.MainStorageResources) = WorkspaceFilePorts(
            WorkspaceDocumentPrivacy(context, storage.workspaceFiles),
            com.deepstudent.features.chat.backend.attachment.ImportChatAttachment(storage.attachmentStreams),
        )
    }
}

/** Narrow optional, lazy tool entry ports; no tool implementations or task state. */
internal class WorkspaceToolPorts(
    val terminal: TerminalSessions? = null,
    val environments: (suspend () -> EnvironmentManager)? = null,
    val execution: (suspend () -> ExecutionSystem)? = null,
    val sync: (suspend () -> com.deepstudent.features.sync.ui.SyncController)? = null,
    val runtime: WorkspaceRuntimeTools = WorkspaceRuntimeTools(),
    val files: WorkspaceFilePorts = WorkspaceFilePorts(),
    val playground: com.deepstudent.features.chat.api.ModelPlaygroundPorts? = null,
)

/**
 * The immutable group of workflow-surface tools the workspace panels consume. It exists so
 * [WorkspaceRuntimeTools] keeps a bounded constructor while the two real consumers still receive
 * the same instances through one named parameter.
 */
internal class WorkspaceWorkflowTools(
    val operations: com.deepstudent.features.workflow.api.WorkflowOperations? = null,
    val planning: com.deepstudent.features.workflow.api.WorkflowPlanningOperations? = null,
    val automation: AutomationWorkspacePort? = null,
)

internal class WorkspaceRuntimeTools(
    val noteImport: com.deepstudent.app.runtime.NoteImportActions? = null,
    val backgroundPower: com.deepstudent.app.terminal.TerminalResidency? = null,
    val schedules: com.deepstudent.app.scheduling.MainSchedules? = null,
    val approvals: CapabilityApprovals? = null,
    val shell: com.deepstudent.services.execution.api.ShellConsole? = null,
    /** Workflow surface: graph operations, graph planning and the automation panel port. */
    val workflow: WorkspaceWorkflowTools = WorkspaceWorkflowTools(),
)
