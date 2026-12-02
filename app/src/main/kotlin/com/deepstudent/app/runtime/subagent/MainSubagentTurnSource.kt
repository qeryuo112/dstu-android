package com.deepstudent.app.runtime.subagent

import com.deepstudent.app.runtime.MainChatModel
import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.app.runtime.agent.chatWorkspaceRoot
import com.deepstudent.app.runtime.skills.isActiveSkillSession
import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.tools.api.ToolBinding

internal class MainSubagentTurnSource(
    private val authority: MainSubagentAuthority,
    private val config: ProviderConfigService,
    private val access: ProviderCallAccess,
) {
    suspend fun append(
        base: MainChatTurnFeatures,
        plan: ChatGenerationPlan,
        slot: ChatGenerationSlot,
        approved: MainChatModel,
    ): MainChatTurnFeatures {
        val sessionId = plan.request.sessionId
        if (!approved.selection.runtime.capabilities.tools || !plan.history?.turn?.conversation?.session.isActiveSkillSession(sessionId)) {
            return base
        }
        val budget = slot.model.budget ?: return base
        if (plan.slots.firstOrNull { it.model.budget != null }?.id != slot.id) return base
        val enabled = authority.capture(sessionId) ?: return base
        val parent = RuntimeTaskGeneration(plan.attempt.taskId, plan.attempt.generation)
        val session = MainSubagentToolSession(parent, slot.id, minOf(2_048uL, budget.treeLimits.maxTokens), enabled, authority) { onUsage ->
            MainSubagentModelWorker(approved, config, access, onUsage)
        }
        val root = chatWorkspaceRoot(sessionId)
        val digest = Digests.sha256HexUtf8("workspace.root\u0000${root.owner}\u0000${root.rootId}")
        val tool = MainScopedChatTool(MainSubagentTool.descriptor, "workspace.$digest", ToolBinding.MAX_DURATION_MILLIS, session::handler)
        return MainChatTurnFeatures(base.projectInstructions, base.additionalReferences, base.scopedTools + tool)
    }
}
