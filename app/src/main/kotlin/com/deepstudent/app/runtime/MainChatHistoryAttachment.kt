package com.deepstudent.app.runtime

import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.ChatAttachmentPath

internal class MainChatHistoryAttachment(
    val reference: DraftAttachmentReference,
    val metadata: AttachmentMetadata,
    val path: ChatAttachmentPath? = null,
    bytes: ByteArray? = null,
) {
    private val snapshot = bytes?.copyOf()
    val bytes: ByteArray? get() = snapshot?.copyOf()

    init {
        require((path == null) xor (snapshot == null)) { "historical attachment needs one verified source" }
        require(metadata.id == reference.attachmentId && metadata.resourceId == reference.resourceId) {
            "historical attachment mapping changed"
        }
    }
}
