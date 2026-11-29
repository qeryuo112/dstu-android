package com.deepstudent.app.workspace

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatDraft
import com.deepstudent.features.chat.ui.ChatAttachmentUi
import com.deepstudent.features.chat.ui.ChatStreamPanel
import com.deepstudent.features.workspace.api.PanelInstance
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Suppress("ktlint:standard:function-naming")
@Composable
internal fun WorkspaceChatEntry(ports: WorkspacePorts, panel: PanelInstance, onTask: (TaskId) -> Unit) {
    val drafts = remember(ports, panel.id) { ports.chatDrafts(panel.id) }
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
    ChatStreamPanel(ports.chat, panel.resource?.id?.let(TaskId::parse), onTask, attachments = tools)
}

private suspend fun importSelected(drafts: WorkspaceChatDrafts, resolver: ContentResolver, uri: Uri, draft: ChatDraft) =
    withContext(Dispatchers.IO) {
        drafts.save(draft)
        val type = resolver.getType(uri) ?: "application/octet-stream"
        val metadata = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { row ->
            if (!row.moveToFirst()) null else (row.getString(0) ?: "attachment") to if (row.isNull(1)) null else row.getLong(1)
        }
        checkNotNull(resolver.openInputStream(uri)).use { source ->
            drafts.attach(StreamAttachmentRequest(metadata?.first ?: "attachment", type, metadata?.second), source)
        }
    }
