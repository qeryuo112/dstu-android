package com.deepstudent.features.chat.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Message rendering and its typed actions; nothing here reads storage or the runtime. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun ChatMessageList(controller: ChatWorkspaceController, state: ChatWorkspaceState, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val messages = state.conversation.messages
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
    LazyColumn(modifier.fillMaxSize().testTag("chat-messages"), state = listState) {
        items(state.conversation.messages, key = ChatVisibleMessage::id) { message ->
            Column(Modifier.fillMaxWidth().padding(8.dp).testTag("chat-message-${message.id}")) {
                Text(if (message.role == "user") "我" else "助手")
                message.blocks.forEach { block -> ChatBlockRow(block) }
                ChatVariantRow(controller, message)
                ChatMessageActions(controller, message, state.contributions.actions, scope)
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatBlockRow(block: ChatVisibleBlock) {
    var expanded by remember(block.id) { mutableStateOf(block.kind != ChatBlockKind.THINKING) }
    Column(Modifier.fillMaxWidth().testTag("chat-block-${block.id}")) {
        TextButton({ expanded = !expanded }, Modifier.testTag("chat-block-toggle-${block.id}")) { Text(blockLabel(block, expanded)) }
        if (expanded && block.kind == ChatBlockKind.TOOL) Text(block.toolResult ?: "无结果")
        block.error?.let { Text("错误：$it") }
    }
}

private fun blockLabel(block: ChatVisibleBlock, expanded: Boolean): String = when (block.kind) {
    ChatBlockKind.CONTENT -> block.text.orEmpty()
    ChatBlockKind.THINKING -> if (expanded) block.text.orEmpty() else "思考（点击展开）"
    ChatBlockKind.TOOL -> "工具 ${block.toolName ?: "未知"} · ${block.status}"
    ChatBlockKind.UNKNOWN -> "未知块 ${block.status}"
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatVariantRow(controller: ChatWorkspaceController, message: ChatVisibleMessage) {
    if (message.variants.isEmpty()) return
    val scope = rememberCoroutineScope()
    message.variants.forEach { variant ->
        val active = variant.id == message.activeVariantId
        FlowRow(Modifier.fillMaxWidth()) {
            Text(
                "${if (active) "●" else "○"} ${variant.modelId ?: "模型"} · ${variant.status ?: "未知"}",
                Modifier.testTag("chat-variant-${variant.id}"),
            )
            FlowRow {
                TextButton(
                    { scope.launch { controller.selectVariant(message.id, variant.id) } },
                    enabled = variant.selectable && !active,
                    modifier = Modifier.testTag("chat-variant-select-${variant.id}"),
                ) { Text("选择") }
                TextButton(
                    { scope.launch { controller.retry(message.id, variant.id) } },
                    enabled = variant.retryable,
                    modifier = Modifier.testTag("chat-variant-retry-${variant.id}"),
                ) { Text("重试") }
                TextButton(
                    { scope.launch { controller.deleteVariant(message.id, variant.id) } },
                    enabled = variant.deletable,
                    modifier = Modifier.testTag("chat-variant-delete-${variant.id}"),
                ) { Text("删除") }
                if (variant.status == "streaming") {
                    TextButton(
                        { scope.launch { controller.cancelVariant(variant.id) } },
                        Modifier.testTag("chat-variant-cancel-${variant.id}"),
                    ) { Text("取消") }
                }
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatMessageActions(
    controller: ChatWorkspaceController,
    message: ChatVisibleMessage,
    actions: List<ChatMessageAction>,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    Row(Modifier.fillMaxWidth()) {
        TextButton(
            { scope.launch { controller.retry(message.id, null) } },
            enabled = message.capabilities.canRetry,
            modifier = Modifier.testTag("chat-message-retry-${message.id}"),
        ) { Text("重试") }
        TextButton(
            { scope.launch { controller.branch(message.id) } },
            enabled = message.capabilities.canBranch,
            modifier = Modifier.testTag("chat-message-branch-${message.id}"),
        ) { Text("分支") }
        TextButton(
            { controller.beginEdit(message) },
            enabled = message.capabilities.canEdit,
            modifier = Modifier.testTag("chat-message-edit-${message.id}"),
        ) { Text("编辑") }
        actions.forEach { action ->
            TextButton(
                { scope.launch { controller.invokeContribution(action.id) } },
                Modifier.testTag("chat-action-${action.id}"),
            ) { Text(action.label) }
        }
    }
}
