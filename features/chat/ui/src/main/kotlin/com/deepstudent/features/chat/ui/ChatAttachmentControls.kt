package com.deepstudent.features.chat.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatDraft
import com.deepstudent.features.chat.api.ChatPanelDrafts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

class ChatAttachmentUi(val drafts: ChatPanelDrafts, val busy: Boolean, val failed: Boolean, val refresh: Int, val pick: (ChatDraft) -> Unit)

internal class ChatDraftEditor {
    var value by mutableStateOf(ChatDraft())
        private set
    var ready by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var dirty by mutableStateOf(false)
        private set

    fun change(value: ChatDraft) {
        this.value = value.copy(confirmation = value.currentConfirmation())
        dirty = true
    }

    suspend fun restore(drafts: ChatPanelDrafts?) {
        try {
            value = drafts?.load() ?: ChatDraft()
            failed = false
            dirty = false
            ready = true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            failed = true
        }
    }

    suspend fun persist(drafts: ChatPanelDrafts?) {
        if (drafts == null || !ready || !dirty) return
        val pending = value
        delay(350)
        try {
            drafts.save(pending)
            if (pending == value) dirty = false
            failed = false
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            failed = true
        }
    }
}

@Composable
internal fun rememberChatDraft(attachments: ChatAttachmentUi?): ChatDraftEditor {
    val editor = remember(attachments?.drafts) { ChatDraftEditor() }
    LaunchedEffect(editor, attachments?.refresh) { editor.restore(attachments?.drafts) }
    LaunchedEffect(editor, editor.value, attachments?.busy) {
        if (attachments?.busy != true) editor.persist(attachments?.drafts)
    }
    return editor
}

@Suppress("ktlint:standard:function-naming")
@Composable
internal fun ChatAttachmentControls(ui: ChatAttachmentUi, editor: ChatDraftEditor, running: Boolean) {
    val draft = editor.value
    val enabled = editor.ready && !running && !ui.busy
    Column {
        TextButton(
            { ui.pick(draft) },
            enabled = enabled && draft.attachments.size < ChatAttachmentOptions.MAX_COUNT,
            modifier = Modifier.testTag("chat-attach"),
        ) { Text("添加附件 (${draft.attachments.size})") }
        if (ui.failed || editor.failed) Text("无法保存附件或草稿")
        if (draft.attachments.isNotEmpty()) {
            MediaOptions(draft, enabled, editor::change)
            draft.attachments.forEach { ref ->
                TextButton({
                    editor.change(draft.copy(attachments = draft.attachments - ref))
                }, enabled = enabled) { Text("移除 ${ref.name}") }
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun MediaOptions(draft: ChatDraft, enabled: Boolean, update: (ChatDraft) -> Unit) {
    Row {
        Checkbox(draft.images, { update(draft.copy(images = it)) }, enabled = enabled)
        Text("模型支持图片")
        Checkbox(draft.audio, { update(draft.copy(audio = it)) }, enabled = enabled)
        Text("模型支持音频")
    }
}
