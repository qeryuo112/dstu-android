package com.deepstudent.features.chat.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.deepstudent.features.chat.api.ChatModelConfirmation

@Suppress("ktlint:standard:function-naming")
@Composable
internal fun ChatModelConfirmationControls(editor: ChatDraftEditor, enabled: Boolean) {
    val draft = editor.value
    val model = draft.model.trim()
    if (model.isEmpty()) return
    val confirmed = draft.currentConfirmation()
    var expanded by remember(draft.endpoint, model) { mutableStateOf(false) }
    var window by remember(draft.endpoint, model, confirmed) { mutableStateOf(confirmed?.window?.toString().orEmpty()) }
    var limit by remember(draft.endpoint, model, confirmed) { mutableStateOf(confirmed?.inputLimit?.toString().orEmpty()) }
    TextButton({ expanded = !expanded }, enabled = enabled, modifier = Modifier.testTag("chat-model-settings")) {
        Text(confirmed?.let { "已确认模型：${it.window} tokens" } ?: "配置模型窗口")
    }
    if (!expanded) return
    Column {
        Text("目录未确认的模型必须先手动确认；修改地址、模型或媒体能力后需重新确认。")
        OutlinedTextField(
            window,
            { window = it.filter(Char::isDigit).take(7) },
            Modifier.fillMaxWidth().testTag("chat-model-window"),
            label = { Text("上下文窗口（token）") },
            singleLine = true,
            enabled = enabled,
        )
        OutlinedTextField(
            limit,
            { limit = it.filter(Char::isDigit).take(7) },
            Modifier.fillMaxWidth().testTag("chat-model-input-limit"),
            label = { Text("输入上限（可选）") },
            singleLine = true,
            enabled = enabled,
        )
        val setting = modelConfirmation(draft.endpoint, model, window, limit, draft.images to draft.audio)
        TextButton(
            {
                editor.change(draft.copy(confirmation = setting))
                expanded = false
            },
            enabled = enabled && setting != null,
            modifier = Modifier.testTag("chat-model-confirm"),
        ) { Text("确认此模型") }
    }
}

private fun modelConfirmation(
    endpoint: String,
    model: String,
    window: String,
    limit: String,
    media: Pair<Boolean, Boolean>,
): ChatModelConfirmation? {
    val size = window.toIntOrNull() ?: return null
    val max = if (limit.isEmpty()) null else limit.toIntOrNull() ?: return null
    return runCatching { ChatModelConfirmation(endpoint, model, size, media.first, media.second, max) }.getOrNull()
}
