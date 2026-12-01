package com.deepstudent.app.runtime

import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.attachment.draftReference
import com.deepstudent.services.providers.api.ResolvedProviderConfig
import com.deepstudent.services.resources.api.Attachments

internal class MainGenerationAttachmentReplay(private val resources: Attachments, private val preparer: MainChatAttachments) :
    MainGenerationAttachments {
    override suspend fun prepare(plan: ChatGenerationPlan, target: ResolvedProviderConfig): StagedChatAttachments? {
        val supplied = plan.request.attachments
        val options = supplied ?: fromSavedUser(plan, target) ?: return null
        if (options.references.isEmpty()) return null
        return preparer.stage(options, target, plan.attempt.taskId, persistAssets = supplied != null)
    }

    private suspend fun fromSavedUser(plan: ChatGenerationPlan, target: ResolvedProviderConfig): ChatAttachmentOptions? {
        if (plan.request.intent is ChatGenerationIntent.Send) return null
        val list = (plan.user.payload.attachments as? JsonValue.Array)?.values.orEmpty()
        val refs = list.mapNotNull { entry ->
            val value = entry as? JsonValue.Object ?: return@mapNotNull null
            val resource = (value["resourceId"] as? JsonValue.Text)?.value ?: return@mapNotNull null
            val data = resources.resolve(ResourceId.parse(resource)) ?: chatAttachmentFailure("ATTACHMENT_NOT_FOUND")
            val path = (value["storagePath"] as? JsonValue.Text)?.value
            if (data.deletedAt != null || (path != null && path.substringAfterLast('/') != data.sha256)) {
                chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
            }
            data.draftReference()
        }
        if (refs.isEmpty()) return null
        val capabilities = target.runtime.capabilities
        return ChatAttachmentOptions(refs.distinctBy { it.attachmentId }, capabilities.images, capabilities.audio)
    }
}
