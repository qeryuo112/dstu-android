package com.deepstudent.features.chat.data

data class ChatBranchAssetCopy(val sourcePath: String, val targetPath: String, val size: Long, val sha256: String)

interface ChatBranchAssetCopies {
    suspend fun copy(value: ChatBranchAssetCopy): Boolean
    suspend fun remove(value: ChatBranchAssetCopy)
}

internal data class ChatBranchAttachmentRow(
    val id: String,
    val messageId: String,
    val size: Long,
    val status: String,
    val storagePath: String?,
    val contentHash: String?,
    val deletedAt: String?,
)
