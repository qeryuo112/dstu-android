package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.app.runtime.skills.isActiveSkillSession
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.tools.api.ToolBinding

internal class MainPtcTurnSource(
    private val upstream: MainChatTurnSource,
    private val authority: MainPtcAuthority,
    private val logger: Logger,
) : MainChatTurnSource {
    override suspend fun capture(plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures {
        val base = upstream.capture(plan, slot)
        val sessionId = plan.request.sessionId
        if (!authority.isEnabled(sessionId) || slot.model.budget == null ||
            !plan.history?.turn?.conversation?.session.isActiveSkillSession(sessionId)
        ) {
            return base
        }
        val parent = RuntimeTaskGeneration(plan.attempt.taskId, plan.attempt.generation)
        val session = MainPtcToolSession(parent, slot.id, authority.childTasks(), logger)
        val tools = listOf(
            MainScopedChatTool(MainPtcToolArguments.run, "chat.ptc.run", ToolBinding.MAX_DURATION_MILLIS, session::runHandler),
            MainScopedChatTool(MainPtcToolArguments.read, "chat.ptc.page", handler = session::readHandler),
        )
        return MainChatTurnFeatures(base.projectInstructions, base.additionalReferences, base.scopedTools + tools)
    }
}
