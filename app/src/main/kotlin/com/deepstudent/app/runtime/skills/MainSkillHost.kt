package com.deepstudent.app.runtime.skills

import com.deepstudent.app.DstuApplication
import com.deepstudent.features.chat.api.ChatRepository
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageKey
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_SESSION
import java.io.InputStream

internal suspend fun DstuApplication.agentSkills(): MainSkillHost =
    checkNotNull(runtime().conversation.skillHost) { "local skill host is not wired into this runtime" }

internal class MainSkillHost(private val local: MainLocalSkills, private val chat: ChatRepository) {
    suspend fun importZip(id: SkillInstallationId, open: () -> InputStream) = local.importZip(id, open)
    suspend fun list() = local.list()
    suspend fun inspect(id: SkillInstallationId) = local.inspect(id)
    suspend fun setTrust(key: SkillPackageKey, allow: Boolean) = local.setTrust(key, allow)

    suspend fun select(sessionId: String, key: SkillPackageKey?) {
        if (key != null) {
            requireSkillSessionId(sessionId)
            if (!chat.load(sessionId)?.session.isActiveSkillSession(sessionId)) throw SkillPackageException(INVALID_SESSION)
        }
        local.select(sessionId, key)
    }
}

internal fun ChatSession?.isActiveSkillSession(sessionId: String): Boolean =
    this != null && id == sessionId && persistStatus == "active" && storage.deletedAt == null
