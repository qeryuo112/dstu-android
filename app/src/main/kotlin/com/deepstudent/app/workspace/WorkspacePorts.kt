package com.deepstudent.app.workspace

import com.deepstudent.app.storage.documents.WorkspaceDocumentPrivacy
import com.deepstudent.features.chat.api.ChatStreams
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
    val terminal: TerminalSessions? get() = tools.terminal
    val environments: (suspend () -> EnvironmentManager)? get() = tools.environments
    val execution: (suspend () -> ExecutionSystem)? get() = tools.execution
    val sync: (suspend () -> com.deepstudent.features.sync.ui.SyncController)? get() = tools.sync

    private val chatDraftsByPanel = ConcurrentHashMap<PanelId, WorkspaceChatDrafts>()
    fun chatDrafts(panel: PanelId): WorkspaceChatDrafts = chatDraftsByPanel.computeIfAbsent(panel) {
        WorkspaceChatDrafts(workspace, it, chat, tools.files.chatImporter)
    }
}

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

internal class WorkspaceRuntimeTools(
    val noteImport: com.deepstudent.app.runtime.NoteImportActions? = null,
    val backgroundPower: com.deepstudent.app.terminal.TerminalResidency? = null,
    val schedules: com.deepstudent.app.scheduling.MainSchedules? = null,
    val approvals: CapabilityApprovals? = null,
    val shell: com.deepstudent.services.execution.api.ShellConsole? = null,
)
