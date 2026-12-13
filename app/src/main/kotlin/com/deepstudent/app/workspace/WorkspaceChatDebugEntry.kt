package com.deepstudent.app.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.ui.text.style.TextOverflow
import com.deepstudent.features.chat.ui.ChatSurface
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.features.workspace.api.PanelInstance
import kotlinx.coroutines.launch

@Suppress("ktlint:standard:function-naming")
@Composable
internal fun WorkspaceChatDebugEntry(ports: WorkspacePorts, panel: PanelInstance, active: Boolean) {
    val drafts = remember(ports, panel.id) { ports.chatDrafts(panel.id) }
    val controller = remember(ports, panel.id) {
        checkNotNull(ports.chatController(panel.id, drafts)) { "S329_DEBUG_CHAT_PORTS_MISSING" }
    }
    val scope = rememberCoroutineScope()
    var result by remember(panel.id) { mutableStateOf<WorkspaceChatDebugCheck?>(null) }
    val state by controller.state.collectAsState()
    BackHandler(enabled = active) { scope.launch { ports.workspace.close(panel.id) } }
    LaunchedEffect(controller) {
        controller.ensureTarget()
        if (controller.state.value.conversation.sessionId == null) controller.startDraftSession()
    }
    Column(Modifier.fillMaxSize().imePadding().testTag(CHAT_DEBUG_ROUTE)) {
        Text(
            "状态：${if (state.conversation.running) "运行中" else "空闲"} · 消息：${state.conversation.messages.size}",
            Modifier.fillMaxWidth().testTag("chat-debug-status"),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(Modifier.fillMaxWidth()) {
            TextButton(
                onClick = { result = runChatDebugSelfCheck(controller) },
                enabled = !state.conversation.running,
                modifier = Modifier.testTag("chat-debug-check"),
            ) { Text("运行离线检查") }
            TextButton(
                onClick = { scope.launch { ports.workspace.close(panel.id) } },
                modifier = Modifier.testTag("chat-debug-back"),
            ) { Text("返回") }
        }
        result?.let {
            Text(
                it.message,
                Modifier.fillMaxWidth().testTag("chat-debug-result"),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ChatSurface(controller, modifier = Modifier.weight(1f))
    }
}
