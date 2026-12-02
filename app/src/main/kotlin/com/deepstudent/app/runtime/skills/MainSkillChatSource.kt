package com.deepstudent.app.runtime.skills

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.chat.backend.context.InjectedContext
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem.BODY_LIMIT_EXCEEDED
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_SESSION

internal class MainSkillChatSource(
    private val workspace: MainChatTurnSource,
    private val local: MainLocalSkills,
    private val logger: Logger = NoopLogger,
) : MainChatTurnSource {
    override suspend fun capture(plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures {
        val base = workspace.capture(plan, slot)
        val sessionId = plan.request.sessionId
        val started = System.nanoTime()
        return try {
            val body = local.selectedBody(sessionId) ?: return base
            if (!plan.history?.turn?.conversation?.session.isActiveSkillSession(sessionId)) throw SkillPackageException(INVALID_SESSION)
            base.withSkill(body.text).also { record(sessionId, "ok", started) }
        } catch (failure: SkillPackageException) {
            record(sessionId, failure.problem.name, started)
            throw failure
        }
    }

    private fun MainChatTurnFeatures.withSkill(body: String): MainChatTurnFeatures {
        if (body.toByteArray(Charsets.UTF_8).size > MAX_SKILL_BODY_BYTES) throw SkillPackageException(BODY_LIMIT_EXCEEDED)
        val block = InjectedContext.FormattedBlock.Text("<selected_skill>\n${InjectedContext.escapeXmlContent(body)}\n</selected_skill>")
        return try {
            MainChatTurnFeatures(projectInstructions, additionalReferences + block, scopedTools)
        } catch (_: IllegalArgumentException) {
            throw SkillPackageException(BODY_LIMIT_EXCEEDED)
        }
    }

    private fun record(sessionId: String, result: String, started: Long) {
        val fields = JsonValue.Object.Builder()
            .put("phase", "capture")
            .put("result", result)
            .put("session_id_sha256", Digests.sha256HexUtf8(sessionId))
            .put("duration_ms", (System.nanoTime() - started) / 1_000_000L)
            .build()
        if (result == "ok") logger.debug("skills.chat", fields) else logger.warn("skills.chat", fields = fields)
    }

    private companion object {
        const val MAX_SKILL_BODY_BYTES = 40_000
    }
}
