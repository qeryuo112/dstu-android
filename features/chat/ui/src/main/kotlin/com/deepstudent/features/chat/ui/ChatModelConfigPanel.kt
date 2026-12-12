package com.deepstudent.features.chat.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Explicit signed provider configuration; the model name never implies authentication. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun ChatModelConfigPanel(
    controller: ChatWorkspaceController,
    index: Int,
    target: ChatModelTarget,
    settingsViewportHeight: Dp,
) {
    Column(Modifier.fillMaxWidth().padding(4.dp).testTag("chat-target-$index")) {
        ChatVendorFields(controller, index, target, settingsViewportHeight)
        ChatProfileFields(controller, index, target, settingsViewportHeight)
        Row {
            ChatThinkingMode.entries.forEach { mode ->
                TextButton(
                    { controller.updateTarget(index, target.copy(profile = target.profile.copy(thinking = mode))) },
                    Modifier.testTag("chat-target-$index-thinking-${mode.name}"),
                ) { Text(if (target.profile.thinking == mode) "● ${mode.label}" else mode.label) }
            }
        }
        if (controller.state.value.composer.targets.size > 1) {
            TextButton({ controller.removeTarget(index) }, Modifier.testTag("chat-target-remove-$index")) { Text("移除此模型") }
        }
    }
}

@Composable
private fun modelFieldModifier(settingsViewportHeight: Dp): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(focused, settingsViewportHeight) {
        if (focused) requester.bringIntoView()
    }
    return Modifier
        .bringIntoViewRequester(requester)
        .onFocusChanged { focused = it.isFocused }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatVendorFields(controller: ChatWorkspaceController, index: Int, target: ChatModelTarget, settingsViewportHeight: Dp) {
    val vendor = target.vendor
    Row(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            vendor.baseUrl,
            { controller.updateTarget(index, target.copy(vendor = vendor.copy(baseUrl = it))) },
            Modifier.weight(1f).then(modelFieldModifier(settingsViewportHeight)).testTag("chat-target-$index-base-url"),
            label = { Text("服务地址") },
            singleLine = true,
        )
        OutlinedTextField(
            vendor.providerType,
            { controller.updateTarget(index, target.copy(vendor = vendor.copy(providerType = it))) },
            Modifier.weight(1f).then(modelFieldModifier(settingsViewportHeight)).testTag("chat-target-$index-provider"),
            label = { Text("提供方类型") },
            singleLine = true,
        )
    }
    Row(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            vendor.protocol,
            { controller.updateTarget(index, target.copy(vendor = vendor.copy(protocol = it))) },
            Modifier.weight(1f).then(modelFieldModifier(settingsViewportHeight)).testTag("chat-target-$index-protocol"),
            label = { Text("协议") },
            singleLine = true,
        )
        OutlinedTextField(
            vendor.authMode,
            { controller.updateTarget(index, target.copy(vendor = vendor.copy(authMode = it))) },
            Modifier.weight(1f).then(modelFieldModifier(settingsViewportHeight)).testTag("chat-target-$index-auth"),
            label = { Text("鉴权类型") },
            singleLine = true,
        )
        OutlinedTextField(
            vendor.credentialReference,
            { controller.updateTarget(index, target.copy(vendor = vendor.copy(credentialReference = it))) },
            Modifier.weight(1f).then(modelFieldModifier(settingsViewportHeight)).testTag("chat-target-$index-credential"),
            label = { Text("凭据引用") },
            singleLine = true,
        )
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatProfileFields(controller: ChatWorkspaceController, index: Int, target: ChatModelTarget, settingsViewportHeight: Dp) {
    val profile = target.profile
    Row(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            profile.model,
            { controller.updateTarget(index, target.copy(profile = profile.copy(model = it))) },
            Modifier.weight(1f).then(modelFieldModifier(settingsViewportHeight)).testTag("chat-target-$index-model"),
            label = { Text("模型") },
            singleLine = true,
        )
        OutlinedTextField(
            profile.window,
            { controller.updateTarget(index, target.copy(profile = profile.copy(window = it.filter(Char::isDigit).take(7)))) },
            Modifier.weight(1f).then(modelFieldModifier(settingsViewportHeight)).testTag("chat-target-$index-window"),
            label = { Text("确认窗口") },
            singleLine = true,
        )
    }
    Row(Modifier.fillMaxWidth()) {
        Checkbox(
            profile.images,
            { controller.updateTarget(index, target.copy(profile = profile.copy(images = it))) },
            Modifier.testTag("chat-target-$index-images"),
        )
        Text("图片")
        Checkbox(
            profile.audio,
            { controller.updateTarget(index, target.copy(profile = profile.copy(audio = it))) },
            Modifier.testTag("chat-target-$index-audio"),
        )
        Text("音频")
        Checkbox(
            profile.tools,
            { controller.updateTarget(index, target.copy(profile = profile.copy(tools = it))) },
            Modifier.testTag("chat-target-$index-tools"),
        )
        Text("工具")
    }
}
