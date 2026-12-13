package com.deepstudent.app.runtime

import com.deepstudent.features.chat.data.ChatBranchAssetCopies
import com.deepstudent.features.chat.data.ChatBranchAssetCopy
import com.deepstudent.services.resources.api.ChatAttachmentId
import com.deepstudent.services.resources.api.ChatAttachmentPath
import com.deepstudent.services.resources.data.assets.ChatAttachmentAssetStore
import java.io.File

internal class MainChatBranchAssetCopies(activeRoot: File) : ChatBranchAssetCopies {
    private val assets = ChatAttachmentAssetStore(activeRoot)

    override suspend fun copy(value: ChatBranchAssetCopy): Boolean {
        val source = ChatAttachmentPath.parse(value.sourcePath)
        val destination = ChatAttachmentPath.parse(value.targetPath)
        require(source.sha256 == value.sha256 && destination.sha256 == value.sha256) { "chat attachment copy hash changed" }
        require(source.attachmentId != destination.attachmentId) { "chat attachment copy owner did not change" }
        return assets.copy(source, destination, value.size, ChatAttachmentId.MAX_BYTES)
    }

    override suspend fun remove(value: ChatBranchAssetCopy) {
        val destination = ChatAttachmentPath.parse(value.targetPath)
        require(destination.sha256 == value.sha256) { "chat attachment cleanup hash changed" }
        assets.remove(destination, value.size, ChatAttachmentId.MAX_BYTES)
    }
}
