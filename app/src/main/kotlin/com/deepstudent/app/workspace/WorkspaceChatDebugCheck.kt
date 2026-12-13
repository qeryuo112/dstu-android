package com.deepstudent.app.workspace

import com.deepstudent.features.chat.ui.ChatModelTarget
import com.deepstudent.features.chat.ui.ChatWorkspaceController

internal data class WorkspaceChatDebugCheck(val success: Boolean, val message: String)

internal fun runChatDebugSelfCheck(controller: ChatWorkspaceController): WorkspaceChatDebugCheck {
    val original = controller.state.value
    if (original.conversation.running) return WorkspaceChatDebugCheck(false, "未通过：聊天正在运行")
    if (original.conversation.sessionId == null) return WorkspaceChatDebugCheck(false, "未通过：独立会话未就绪")
    val originalTarget = original.composer.targets.firstOrNull()
        ?: return WorkspaceChatDebugCheck(false, "未通过：模型选项未就绪")
    var failure = false
    try {
        controller.updatePrompt(PROBE_PROMPT)
        check(controller.state.value.composer.prompt == PROBE_PROMPT)
        controller.updateTarget(0, probeModel(originalTarget))
        check(controller.state.value.composer.targets.firstOrNull()?.profile?.model == PROBE_MODEL)
        controller.toggleSessions()
        check(controller.state.value.list.collapsed != original.list.collapsed)
    } catch (_: Exception) {
        failure = true
    } finally {
        controller.updateTarget(0, originalTarget)
        controller.updatePrompt(original.composer.prompt)
        if (controller.state.value.list.collapsed != original.list.collapsed) controller.toggleSessions()
    }
    if (failure || controller.state.value != original) {
        return WorkspaceChatDebugCheck(false, "未通过：状态检查或恢复失败")
    }
    return WorkspaceChatDebugCheck(true, "通过：输入、状态、模型选项与会话面板已恢复")
}

private fun probeModel(target: ChatModelTarget): ChatModelTarget = target.copy(profile = target.profile.copy(model = PROBE_MODEL))

private const val PROBE_PROMPT = "s329-chat-debug-probe"
private const val PROBE_MODEL = "s329-chat-debug-model"
