package com.deepstudent.app.runtime

import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.features.chat.backend.attachment.BoundedAttachmentReader
import com.deepstudent.features.chat.backend.attachment.ChatAttachmentBudgets
import com.deepstudent.features.chat.backend.attachment.ChatAttachmentRef
import com.deepstudent.features.chat.backend.attachment.DeepSeekDocumentUploader
import com.deepstudent.features.chat.backend.attachment.DeepSeekFilesGate
import com.deepstudent.features.chat.backend.attachment.DeepSeekUploadTarget
import com.deepstudent.services.providers.api.ResolvedProviderConfig
import com.deepstudent.services.resources.api.Attachments

internal class MainChatUploadPlan(private val resources: Attachments, private val files: MainDeepSeekFiles) {
    suspend fun upload(
        options: ChatAttachmentOptions,
        resolved: ResolvedProviderConfig,
        reader: BoundedAttachmentReader,
    ): Map<String, String> {
        val target =
            DeepSeekUploadTarget(resolved.baseUrl, resolved.profile.model, resolved.protocol, resolved.profile.id, options.filesEnabled)
        if (!DeepSeekFilesGate.enabled(target.baseUrl, target.model, target.protocol, target.filesEnabled)) return emptyMap()
        val refs = options.references.mapNotNull { uploadable(it) }
        if (refs.isEmpty()) return emptyMap()
        val result = files.uploader(reader, resolved).uploadAll(DeepSeekDocumentUploader.Plan(target, refs))
        return when (result) {
            is DeepSeekDocumentUploader.UploadBatch.Completed -> {
                if (result.skipped.isNotEmpty()) chatAttachmentFailure(DeepSeekFilesGate.CODE_UNSUPPORTED_NAME)
                result.providerFileIds
            }

            is DeepSeekDocumentUploader.UploadBatch.Failed -> chatAttachmentFailure(result.code)
        }
    }

    private suspend fun uploadable(reference: DraftAttachmentReference): ChatAttachmentRef? {
        val source = resources.resolve(reference.resourceId) ?: chatAttachmentFailure("ATTACHMENT_NOT_FOUND")
        if (source.deletedAt != null || source.id != reference.attachmentId || source.sha256 != reference.sha256) {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
        if (source.mediaType.startsWith("image/") || source.mediaType.startsWith("audio/")) return null
        if (ChatAttachmentBudgets.deepseekDocumentPurpose(source.name) == null) return null
        return ChatAttachmentRef(source.id, source.sha256, source.name)
    }
}
