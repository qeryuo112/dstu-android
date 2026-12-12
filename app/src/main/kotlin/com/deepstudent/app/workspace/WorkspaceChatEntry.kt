package com.deepstudent.app.workspace

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatDraft
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.chat.ui.ChatAttachmentUi
import com.deepstudent.features.chat.ui.ChatStreamPanel
import com.deepstudent.features.chat.ui.ChatSurface
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.features.workspace.api.OpenPanel
import com.deepstudent.features.workspace.api.PanelInstance
import com.deepstudent.features.workspace.api.ResourceKey
import com.deepstudent.features.workspace.api.WorkspacePanelKeys
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The workspace chat panel. Formal ports render the session/conversation surface; a fixture without
 * them keeps the legacy single-turn panel and its `chat-task` resource.
 */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun WorkspaceChatEntry(ports: WorkspacePorts, panel: PanelInstance, active: Boolean) {
    val drafts = remember(ports, panel.id) { ports.chatDrafts(panel.id) }
    val controller = remember(ports, panel.id) { ports.chatController(panel.id, drafts) }
    if (controller == null) {
        LegacyWorkspaceChatEntry(ports, panel, drafts)
    } else {
        FormalWorkspaceChatEntry(ports, panel, drafts, controller, active)
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun LegacyWorkspaceChatEntry(ports: WorkspacePorts, panel: PanelInstance, drafts: WorkspaceChatDrafts) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<ChatDraft?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val snapshot = pending
        pending = null
        if (snapshot != null && uri != null) {
            busy = true
            scope.launch {
                try {
                    importSelected(drafts, resolver, uri, snapshot)
                    refresh++
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    failed = true
                } finally {
                    busy = false
                }
            }
        }
    }
    val tools = if (ports.tools.files.chatImporter == null) {
        null
    } else {
        ChatAttachmentUi(drafts, busy, failed, refresh) { draft ->
            failed = false
            pending = draft
            picker.launch(arrayOf("*/*"))
        }
    }
    ChatStreamPanel(ports.chat, panel.resource?.id?.let(TaskId::parse), { task ->
        scope.launch { ports.workspace.updateResource(panel.id, ResourceKey("chat-task", task.value)) }
    }, attachments = tools)
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun FormalWorkspaceChatEntry(
    ports: WorkspacePorts,
    panel: PanelInstance,
    drafts: WorkspaceChatDrafts,
    controller: ChatWorkspaceController,
    active: Boolean,
) {
    val scope = rememberCoroutineScope()
    val state by controller.state.collectAsState()
    val pick = rememberAttachmentPicker(controller, drafts)
    LaunchedEffect(controller, panel.resource?.canonical, active) { restoreSession(controller, panel.resource) }
    val sessionId = state.conversation.sessionId
    LaunchedEffect(controller, sessionId) { publishSession(ports, panel, sessionId) }
    ChatSurface(controller, onBack = { scope.launch { returnToCaller(ports, panel) } }, pickAttachment = attachmentPicker(ports, pick))
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun rememberAttachmentPicker(controller: ChatWorkspaceController, drafts: WorkspaceChatDrafts): () -> Unit {
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.contentResolver
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { runCatching { importAttachment(drafts, resolver, uri) }.onSuccess { controller.reloadDraft() } }
    }
    return { launcher.launch(arrayOf("*/*")) }
}

private suspend fun restoreSession(controller: ChatWorkspaceController, resource: ResourceKey?) {
    val sessionId = resource?.let(::sessionIdOf) ?: return
    if (controller.state.value.conversation.sessionId != sessionId) runCatching { controller.openSession(sessionId) }
}

private suspend fun publishSession(ports: WorkspacePorts, panel: PanelInstance, sessionId: String?) {
    if (sessionId != null && panel.resource?.id != sessionId) {
        runCatching { ports.workspace.updateResource(panel.id, ResourceKey("chat-session", sessionId)) }
    }
}

private fun attachmentPicker(ports: WorkspacePorts, pick: () -> Unit): (() -> Unit)? =
    if (ports.tools.files.chatImporter == null) null else pick

/** A legacy `chat-task` resource still resolves to the session the frozen turn contract wrote. */
private fun sessionIdOf(resource: ResourceKey): String? = when (resource.type) {
    "chat-session" -> resource.id
    "chat-task" -> runCatching { ChatTurnContract.sessionId(TaskId.parse(resource.id)) }.getOrNull()
    else -> null
}

/** Back returns to the calling panel; without one the workspace home (notes) is opened. */
private suspend fun returnToCaller(ports: WorkspacePorts, panel: PanelInstance) {
    val layout = ports.workspace.state.value.layout
    val caller = layout.panels.lastOrNull { it.id != panel.id }
    if (caller == null) ports.workspace.open(OpenPanel(WorkspacePanelKeys.Notes)) else ports.workspace.focus(caller.id)
}

private suspend fun importSelected(drafts: WorkspaceChatDrafts, resolver: ContentResolver, uri: Uri, draft: ChatDraft) =
    withContext(Dispatchers.IO) {
        drafts.save(draft)
        drafts.attach(streamRequest(resolver, uri), checkNotNull(resolver.openInputStream(uri)))
    }

private suspend fun importAttachment(drafts: WorkspaceChatDrafts, resolver: ContentResolver, uri: Uri) = withContext(Dispatchers.IO) {
    drafts.attach(streamRequest(resolver, uri), checkNotNull(resolver.openInputStream(uri)))
}

private fun streamRequest(resolver: ContentResolver, uri: Uri): StreamAttachmentRequest {
    val type = resolver.getType(uri) ?: "application/octet-stream"
    val metadata = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
        if (!row.moveToFirst()) null else (row.getString(0) ?: "attachment") to if (row.isNull(1)) null else row.getLong(1)
    }
    return StreamAttachmentRequest(metadata?.first ?: "attachment", type, metadata?.second)
}
