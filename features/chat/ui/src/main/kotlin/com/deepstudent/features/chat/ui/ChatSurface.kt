package com.deepstudent.features.chat.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Formal chat surface: session list, conversation, approvals and composer over typed ports.
 * Leaving or rotating only stops and rebuilds observation; it never resubmits or cancels a task.
 */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
fun ChatSurface(
    controller: ChatWorkspaceController,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    pickAttachment: (() -> Unit)? = null,
) {
    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val taskId = state.conversation.taskId
    LaunchedEffect(controller) {
        controller.ensureTarget()
        controller.refreshSessions()
        controller.reloadDraft()
    }
    LaunchedEffect(controller, taskId) { taskId?.let { controller.observe(it) } }
    LaunchedEffect(controller, taskId) { controller.observeApprovals(taskId) }
    BoxWithConstraints(modifier.fillMaxSize().testTag("chat-surface")) {
        val viewport = ChatViewport(wide = maxWidth >= 600.dp, compact = maxHeight <= 500.dp)
        Column(Modifier.fillMaxSize()) {
            if (!viewport.compact) ChatSurfaceHeader(controller, state, onBack, scope)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                ChatConversationLayout(
                    controller = controller,
                    state = state,
                    pickAttachment = pickAttachment,
                    viewport = viewport,
                    modifier = Modifier.fillMaxSize(),
                )
                if (viewport.compact) {
                    ChatSurfaceCompactOverlay(controller, state, onBack, scope, viewport.wide)
                }
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatSurfaceHeader(
    controller: ChatWorkspaceController,
    state: ChatWorkspaceState,
    onBack: (() -> Unit)?,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    Row(Modifier.fillMaxWidth().padding(4.dp)) {
        if (onBack != null) TextButton(onBack, Modifier.testTag("chat-back")) { Text("返回") }
        TextButton({ controller.startDraftSession() }, Modifier.testTag("chat-new-session")) { Text("新会话") }
        TextButton({ controller.toggleSessions() }, Modifier.testTag("chat-sessions-toggle")) {
            Text(if (state.list.collapsed) "展开会话" else "收起会话")
        }
        state.conversation.terminal?.let { Text(it, Modifier.testTag("chat-terminal")) }
        if (state.conversation.readOnly) Text("只读会话", Modifier.testTag("chat-read-only"))
    }
}

private data class ChatViewport(val wide: Boolean, val compact: Boolean) {
    val conversationMinimum get() = if (compact) 128.dp else 0.dp
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatConversationLayout(
    controller: ChatWorkspaceController,
    state: ChatWorkspaceState,
    pickAttachment: (() -> Unit)?,
    viewport: ChatViewport,
    modifier: Modifier,
) {
    var modelSettingsExpanded by remember { mutableStateOf(false) }
    val onModelSettingsExpandedChange: (Boolean) -> Unit = { modelSettingsExpanded = it }
    if (viewport.wide) {
        Row(modifier.fillMaxSize()) {
            if (!state.list.collapsed) ChatSessionListPanel(controller, state, Modifier.width(280.dp))
            ChatConversationColumn(
                controller,
                state,
                pickAttachment,
                viewport,
                Modifier.weight(1f).heightIn(min = viewport.conversationMinimum),
                modelSettingsExpanded,
                onModelSettingsExpandedChange,
            )
        }
    } else {
        Column(modifier.fillMaxSize()) {
            if (!viewport.compact && !state.list.collapsed) {
                ChatSessionListPanel(controller, state, Modifier.fillMaxWidth().heightIn(max = 180.dp))
            }
            ChatConversationColumn(
                controller = controller,
                state = state,
                pickAttachment = pickAttachment,
                viewport = viewport,
                modifier = Modifier.weight(1f).fillMaxWidth().heightIn(min = viewport.conversationMinimum),
                modelSettingsExpanded = modelSettingsExpanded,
                onModelSettingsExpandedChange = onModelSettingsExpandedChange,
            )
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatSurfaceCompactOverlay(
    controller: ChatWorkspaceController,
    state: ChatWorkspaceState,
    onBack: (() -> Unit)?,
    scope: kotlinx.coroutines.CoroutineScope,
    wide: Boolean,
) {
    Column(Modifier.fillMaxWidth()) {
        ChatSurfaceHeader(controller, state, onBack, scope)
        if (!wide && !state.list.collapsed) {
            ChatSessionListPanel(controller, state, Modifier.fillMaxWidth().heightIn(max = 32.dp))
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatConversationColumn(
    controller: ChatWorkspaceController,
    state: ChatWorkspaceState,
    pickAttachment: (() -> Unit)?,
    viewport: ChatViewport,
    modifier: Modifier,
    modelSettingsExpanded: Boolean,
    onModelSettingsExpandedChange: (Boolean) -> Unit,
) {
    val compact = viewport.compact
    val compactHeaderHeight = if (compact) 48.dp else 0.dp
    val compactSessionListHeight = if (compact && !viewport.wide && !state.list.collapsed) 32.dp else 0.dp
    val compactMessageListMinimum = if (compact) 48.dp else 0.dp
    val settingsViewportReserve = compactHeaderHeight + compactSessionListHeight + compactMessageListMinimum
    Column(
        modifier.fillMaxWidth().fillMaxHeight().testTag("chat-conversation"),
    ) {
        ChatMessageList(controller, state, Modifier.weight(1f))
        ChatApprovalBar(controller, state, compact, if (compact) Modifier.height(56.dp) else Modifier)
        ChatComposerPanel(
            controller = controller,
            state = state,
            pickAttachment = pickAttachment,
            compact = compact,
            modelSettingsExpanded = modelSettingsExpanded,
            settingsViewportReserve = settingsViewportReserve,
            onModelSettingsExpandedChange = onModelSettingsExpandedChange,
        )
    }
}
