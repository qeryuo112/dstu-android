package com.deepstudent.features.chat.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Input, model targets, attachment references and typed composer contributions. */
private data class ComposerLayout(
    val panelPadding: Dp,
    val panelHeight: Dp?,
    val contentHeight: Dp?,
    val contentMinHeight: Dp,
    val contentMaxHeight: Dp,
    val fixedHeight: Dp?,
)

private fun composerLayout(compact: Boolean, settingsExpanded: Boolean, settingsMaxHeight: Dp): ComposerLayout = when {
    compact && !settingsExpanded -> ComposerLayout(
        panelPadding = 0.dp,
        panelHeight = 72.dp,
        contentHeight = 16.dp,
        contentMinHeight = 16.dp,
        contentMaxHeight = 16.dp,
        fixedHeight = 56.dp,
    )

    compact -> ComposerLayout(
        panelPadding = 0.dp,
        panelHeight = null,
        contentHeight = null,
        contentMinHeight = minOf(56.dp, settingsMaxHeight),
        contentMaxHeight = settingsMaxHeight,
        fixedHeight = 56.dp,
    )

    else -> ComposerLayout(
        panelPadding = 8.dp,
        panelHeight = null,
        contentHeight = null,
        contentMinHeight = 0.dp,
        contentMaxHeight = 280.dp,
        fixedHeight = null,
    )
}

private fun Modifier.heightWhenPresent(value: Dp?): Modifier = value?.let { height(it) } ?: this

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun ChatComposerPanel(
    controller: ChatWorkspaceController,
    state: ChatWorkspaceState,
    pickAttachment: (() -> Unit)?,
    compact: Boolean,
    modelSettingsExpanded: Boolean,
    settingsViewportReserve: Dp,
    onModelSettingsExpandedChange: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val composer = state.composer
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val settingsMaxHeight = if (compact && modelSettingsExpanded) {
            (maxHeight - 56.dp - settingsViewportReserve).coerceIn(0.dp, 144.dp)
        } else {
            if (compact) 16.dp else 280.dp
        }
        val layout = composerLayout(compact, modelSettingsExpanded, settingsMaxHeight)
        Column(
            Modifier.fillMaxWidth().heightWhenPresent(layout.panelHeight).padding(layout.panelPadding).testTag("chat-composer"),
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .heightWhenPresent(layout.contentHeight)
                    .heightIn(min = layout.contentMinHeight, max = layout.contentMaxHeight)
                    .verticalScroll(rememberScrollState()),
            ) {
                ChatAttachmentRow(controller, state, pickAttachment)
                ChatModelSettings(controller, composer.targets, modelSettingsExpanded, layout.contentMaxHeight) {
                    onModelSettingsExpandedChange(!modelSettingsExpanded)
                }
                state.contributions.commands.forEach { command ->
                    TextButton(
                        { scope.launch { controller.invokeContribution(command.id) } },
                        Modifier.testTag("chat-command-${command.id}"),
                    ) { Text(command.label) }
                }
                state.errorCode?.let { Text(it, Modifier.testTag("chat-error")) }
            }
            ChatComposerFixedControls(controller, state, composer, scope, layout)
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatComposerFixedControls(
    controller: ChatWorkspaceController,
    state: ChatWorkspaceState,
    composer: ChatComposerState,
    scope: kotlinx.coroutines.CoroutineScope,
    layout: ComposerLayout,
) {
    Column(
        Modifier.fillMaxWidth().heightWhenPresent(layout.fixedHeight).semantics {
            verticalScrollAxisRange = ScrollAxisRange(value = { 0f }, maxValue = { 0f }, reverseScrolling = false)
            scrollBy { _, _ -> true }
        },
    ) {
        Row(Modifier.fillMaxWidth().heightWhenPresent(layout.fixedHeight)) {
            OutlinedTextField(
                composer.prompt,
                { controller.updatePrompt(it) },
                Modifier.weight(1f).testTag("chat-prompt"),
                label = { Text(if (composer.editingMessageId == null) "消息" else "编辑消息") },
                maxLines = 4,
            )
            IconButton(
                { scope.launch { if (state.conversation.running) controller.cancel() else controller.send() } },
                enabled = !state.conversation.readOnly,
                modifier = Modifier.testTag(if (state.conversation.running) "chat-stop" else "chat-send"),
            ) {
                Icon(
                    if (state.conversation.running) Icons.Default.Stop else Icons.AutoMirrored.Filled.Send,
                    if (state.conversation.running) "停止" else "发送",
                )
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatModelSettings(
    controller: ChatWorkspaceController,
    targets: List<ChatModelTarget>,
    expanded: Boolean,
    settingsViewportHeight: Dp,
    onToggle: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        ChatModelSettingsSummary(targets, expanded, onToggle)
        if (expanded) {
            targets.forEachIndexed { index, target ->
                ChatModelConfigPanel(controller, index, target, settingsViewportHeight)
            }
            if (targets.size < ChatWorkspaceController.MAX_TARGETS) {
                TextButton({ controller.addTarget(controller.newTarget()) }, Modifier.testTag("chat-target-add")) { Text("并行添加模型") }
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatModelSettingsSummary(targets: List<ChatModelTarget>, expanded: Boolean, onToggle: () -> Unit) {
    val primary = targets.firstOrNull()
    val model = primary?.profile?.model?.takeIf(String::isNotBlank) ?: "未选择模型"
    val thinking = primary?.profile?.thinking?.label ?: ChatThinkingMode.DEFAULT.label
    Row(Modifier.fillMaxWidth()) {
        Text(
            "${targets.size} 个模型 · $model · 思考：$thinking",
            Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        TextButton(onToggle, Modifier.testTag("chat-model-settings-toggle")) {
            Text(if (expanded) "收起模型设置" else "展开模型设置")
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatAttachmentRow(controller: ChatWorkspaceController, state: ChatWorkspaceState, pickAttachment: (() -> Unit)?) {
    val composer = state.composer
    Row(Modifier.fillMaxWidth()) {
        composer.attachments.forEach { reference ->
            TextButton(
                { controller.removeAttachment(reference) },
                Modifier.testTag("chat-attachment-${reference.attachmentId}"),
            ) { Text("移除 ${reference.name}") }
        }
        if (pickAttachment != null) {
            TextButton(pickAttachment, Modifier.testTag("chat-attach")) { Text("添加附件 (${composer.attachments.size})") }
        }
    }
}
