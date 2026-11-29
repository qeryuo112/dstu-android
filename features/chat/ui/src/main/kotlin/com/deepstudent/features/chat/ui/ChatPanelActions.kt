package com.deepstudent.features.chat.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatDraft
import com.deepstudent.features.chat.api.ChatPanelDrafts
import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.chat.api.ChatStreams
import kotlinx.coroutines.CancellationException

internal class ChatPanelActions(private val streams: ChatStreams, private val onTask: (TaskId) -> Unit) {
    var submitting by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    suspend fun submit(running: Boolean, taskId: TaskId?, draft: ChatDraft, drafts: ChatPanelDrafts?) {
        try {
            failed = false
            if (running) {
                taskId?.let { streams.cancel(it) }
            } else {
                submitting = true
                val task = drafts?.submit(draft) ?: streams.start(
                    ChatStreamRequest(
                        draft.endpoint,
                        draft.prompt,
                        draft.model.trim().takeIf { it.isNotEmpty() },
                        confirmation = draft.currentConfirmation(),
                    ),
                )
                onTask(task)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            submitting = false
        }
    }
}
