package com.deepstudent.app.runtime

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.attachment.draftReference
import com.deepstudent.features.chat.data.SqlChatHistoryAttachment
import com.deepstudent.features.chat.data.SqlChatHistoryAttachments
import com.deepstudent.services.providers.api.ResolvedProviderConfig
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStorage
import com.deepstudent.services.resources.api.AttachmentTimes
import com.deepstudent.services.resources.api.Attachments
import com.deepstudent.services.resources.api.ChatAttachmentId
import com.deepstudent.services.resources.api.ChatAttachmentPath
import java.util.Base64
import java.util.Locale

internal class MainGenerationAttachmentReplay(
    private val resources: Attachments,
    private val historyRows: SqlChatHistoryAttachments,
    private val preparer: MainChatAttachments,
) : MainGenerationAttachments {
    override suspend fun prepare(plan: ChatGenerationPlan, target: ResolvedProviderConfig): StagedChatAttachments? {
        val supplied = plan.request.attachments
        if (supplied != null) {
            if (supplied.references.isEmpty()) return null
            return preparer.stage(supplied, target, plan.attempt.taskId, persistAssets = true)
        }
        if (plan.request.intent is ChatGenerationIntent.Send) return null
        val saved = fromSavedUser(plan, target) ?: return null
        return preparer.stage(
            saved.options,
            target,
            plan.attempt.taskId,
            persistAssets = false,
            historyAttachments = saved.history,
        )
    }

    private suspend fun fromSavedUser(plan: ChatGenerationPlan, target: ResolvedProviderConfig): SavedAttachments? {
        val entries = (plan.user.payload.attachments as? JsonValue.Array)?.values.orEmpty()
        if (entries.isEmpty()) return null
        if (entries.size > ChatAttachmentOptions.MAX_COUNT) chatAttachmentFailure("ATTACHMENT_BUDGET")
        val resolved = mutableListOf<ReplayedAttachment>()
        val seenIds = hashSetOf<String>()
        var inlineBytes = 0L
        for (entry in entries) {
            val value = entry as? JsonValue.Object ?: chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
            rememberAttachmentId(value, seenIds)
            resolveSavedAttachment(plan, value, INLINE_MAX_BYTES - inlineBytes)?.let { item ->
                resolved += item
                inlineBytes += item.inlineSize
            }
        }
        if (resolved.isEmpty()) return null
        val references = resolved.map(ReplayedAttachment::reference)
        validateReferenceIdentities(references)
        val capabilities = target.runtime.capabilities
        return SavedAttachments(
            ChatAttachmentOptions(references, capabilities.images, capabilities.audio),
            resolved.mapNotNull {
                it.history
            },
        )
    }

    private fun rememberAttachmentId(value: JsonValue.Object, seenIds: MutableSet<String>) {
        val id = savedText(value, "id")?.takeIf(String::isNotBlank) ?: return
        if (!seenIds.add(id)) chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
    }

    private fun validateReferenceIdentities(references: List<DraftAttachmentReference>) {
        if (references.map { it.attachmentId }.distinct().size != references.size) {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
    }

    private suspend fun resolveSavedAttachment(
        plan: ChatGenerationPlan,
        value: JsonValue.Object,
        inlineBudget: Long,
    ): ReplayedAttachment? {
        val source = savedSource(plan, value)
        if (source.resourceId != null) return resolveVfsAttachment(value, source)
        val row = source.row ?: return resolvePreview(plan, value, source.storagePath, inlineBudget)
        return resolvePersistentAttachment(plan, value, row)
    }

    private suspend fun savedSource(plan: ChatGenerationPlan, value: JsonValue.Object): SavedAttachmentSource {
        val id = savedId(value)
        val resourceId = savedResourceId(value)
        val row = findOwnedRow(plan, id)
        validateRowIfPresent(row, plan, id, value)
        val storagePath = savedStoragePath(value)
        validateDeclaredPath(row, storagePath)
        return SavedAttachmentSource(id, resourceId, row, storagePath)
    }

    private fun savedId(value: JsonValue.Object): String? {
        val id = savedText(value, "id")?.takeIf(String::isNotBlank)
        if (value.containsKey("id") && id == null) chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        return id
    }

    private suspend fun findOwnedRow(plan: ChatGenerationPlan, id: String?): SqlChatHistoryAttachment? {
        if (id == null) return null
        val lookup = historyRows.lookup(plan.request.sessionId, plan.user.id, id)
        if (lookup.row == null && lookup.idExists) chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        return lookup.row
    }

    private fun validateRowIfPresent(row: SqlChatHistoryAttachment?, plan: ChatGenerationPlan, id: String?, value: JsonValue.Object) {
        row?.let { validateRowOwner(it, plan, checkNotNull(id), value) }
    }

    private fun validateDeclaredPath(row: SqlChatHistoryAttachment?, path: String?) {
        if (row == null && path != null) chatAttachmentFailure("ATTACHMENT_NOT_FOUND")
    }

    private suspend fun resolveVfsAttachment(value: JsonValue.Object, source: SavedAttachmentSource): ReplayedAttachment {
        val expectedResourceId = checkNotNull(source.resourceId)
        val resource = resources.resolve(expectedResourceId) ?: chatAttachmentFailure("ATTACHMENT_NOT_FOUND")
        if (resource.deletedAt != null || resource.resourceId != expectedResourceId) {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
        source.row?.let { validateVfsRow(it, resource) }
        validateSavedHash(value, resource.sha256)
        val reference = source.row?.let {
            DraftAttachmentReference(resource.resourceId, resource.id, resource.sha256, it.name)
        } ?: resource.draftReference()
        return ReplayedAttachment(reference)
    }

    private fun resolvePersistentAttachment(
        plan: ChatGenerationPlan,
        value: JsonValue.Object,
        row: SqlChatHistoryAttachment,
    ): ReplayedAttachment {
        val path = canonicalRowPath(row)
        validateSavedHash(value, path.sha256)
        val reference = localReference(plan, row.id, row.name, path.sha256)
        val metadata = AttachmentMetadata(
            id = reference.attachmentId,
            resourceId = reference.resourceId,
            name = row.name,
            mediaType = row.mimeType,
            storage = AttachmentStorage(row.size, path.sha256, null),
            times = AttachmentTimes("1970-01-01T00:00:00Z", "1970-01-01T00:00:00Z", null),
        )
        return ReplayedAttachment(reference, MainChatHistoryAttachment(reference, metadata, path = path))
    }

    private fun resolvePreview(
        plan: ChatGenerationPlan,
        value: JsonValue.Object,
        storagePath: String?,
        inlineBudget: Long,
    ): ReplayedAttachment? {
        if (storagePath != null) chatAttachmentFailure("ATTACHMENT_NOT_FOUND")
        val preview = savedText(value, "previewUrl")
        if (preview == null) {
            if (declaresReadyAttachment(value)) chatAttachmentFailure("ATTACHMENT_NOT_FOUND")
            return null
        }
        if (!preview.startsWith("data:")) chatAttachmentFailure("ATTACHMENT_NOT_FOUND")
        val history = inlineAttachment(plan, value, preview, inlineBudget)
        return ReplayedAttachment(history.reference, history, history.metadata.size)
    }

    private fun validateRowOwner(row: SqlChatHistoryAttachment, plan: ChatGenerationPlan, declaredId: String, value: JsonValue.Object) {
        if (!rowBelongsToUser(row, plan, declaredId) || !rowMetadataMatches(row, value)) {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
    }

    private fun rowBelongsToUser(row: SqlChatHistoryAttachment, plan: ChatGenerationPlan, declaredId: String): Boolean =
        row.id == declaredId && row.sessionId == plan.request.sessionId && row.messageId == plan.user.id &&
            row.messageRole == "user" && row.messageDeletedAt == null && row.deletedAt == null && row.status == "ready" &&
            row.size in 0..ChatAttachmentId.MAX_BYTES

    private fun rowMetadataMatches(row: SqlChatHistoryAttachment, value: JsonValue.Object): Boolean =
        rowDescriptiveMetadataMatches(row, value) && rowStorageMetadataMatches(row, value)

    private fun rowDescriptiveMetadataMatches(row: SqlChatHistoryAttachment, value: JsonValue.Object): Boolean {
        val name = savedText(value, "name")
        val mime = savedText(value, "mimeType")
        val status = savedText(value, "status")
        return (name == null || name == row.name) && (mime == null || mime.equals(row.mimeType, ignoreCase = true)) &&
            (status == null || status == row.status)
    }

    private fun rowStorageMetadataMatches(row: SqlChatHistoryAttachment, value: JsonValue.Object): Boolean {
        val size = savedSize(value)
        val storagePath = savedStoragePath(value)
        return (size == null || size <= ChatAttachmentId.MAX_BYTES + 2) &&
            (storagePath == null || storagePath == row.storagePath)
    }

    private fun validateVfsRow(row: SqlChatHistoryAttachment, data: com.deepstudent.services.resources.api.AttachmentMetadata) {
        if (!vfsMetadataMatches(row, data) || !vfsStoragePathMatches(row, data)) {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
    }

    private fun vfsMetadataMatches(
        row: SqlChatHistoryAttachment,
        data: com.deepstudent.services.resources.api.AttachmentMetadata,
    ): Boolean = row.size == data.size && row.mimeType.equals(data.mediaType, ignoreCase = true) &&
        (row.contentHash == null || row.contentHash == data.sha256)

    private fun vfsStoragePathMatches(
        row: SqlChatHistoryAttachment,
        data: com.deepstudent.services.resources.api.AttachmentMetadata,
    ): Boolean {
        val path = row.storagePath ?: return true
        if (!path.startsWith(ATTACHMENT_PATH_PREFIX)) return true
        val canonical = runCatching { ChatAttachmentPath.parse(path) }.getOrElse {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
        return canonical.attachmentId.value == row.id && canonical.sha256 == row.contentHash && canonical.sha256 == data.sha256
    }

    private fun canonicalRowPath(row: SqlChatHistoryAttachment): ChatAttachmentPath {
        val raw = row.storagePath ?: chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        val path = runCatching { ChatAttachmentPath.parse(raw) }.getOrElse {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
        if (path.attachmentId.value != row.id || path.sha256 != row.contentHash || row.contentHash == null) {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
        return path
    }

    private fun inlineAttachment(
        plan: ChatGenerationPlan,
        value: JsonValue.Object,
        url: String,
        maxBytes: Long,
    ): MainChatHistoryAttachment {
        val payload = decodeInline(url, maxBytes)
        validateInlineMetadata(value, payload)
        val name = savedText(value, "name")?.takeIf(String::isNotBlank)
            ?: savedText(value, "id")?.takeIf(String::isNotBlank)
            ?: "attachment"
        val digest = Digests.sha256Hex(payload.bytes)
        validateSavedHash(value, digest)
        val reference = localReference(plan, savedText(value, "id").orEmpty(), name, digest)
        val metadata = AttachmentMetadata(
            id = reference.attachmentId,
            resourceId = reference.resourceId,
            name = name,
            mediaType = payload.mime,
            storage = AttachmentStorage(payload.bytes.size.toLong(), digest, null),
            times = AttachmentTimes("1970-01-01T00:00:00Z", "1970-01-01T00:00:00Z", null),
        )
        return MainChatHistoryAttachment(reference, metadata, bytes = payload.bytes)
    }

    private fun decodeInline(url: String, maxBytes: Long): InlinePayload {
        val match = INLINE_DATA_URL.matchEntire(url) ?: chatAttachmentFailure("ATTACHMENT_FORMAT")
        val encoded = match.groupValues[2]
        if (maxBytes < 0 || encoded.length.toLong() > (maxBytes + 2) / 3 * 4) chatAttachmentFailure("ATTACHMENT_BUDGET")
        val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrElse {
            chatAttachmentFailure("ATTACHMENT_FORMAT")
        }
        if (bytes.size.toLong() > maxBytes) chatAttachmentFailure("ATTACHMENT_BUDGET")
        return InlinePayload(match.groupValues[1], bytes, encoded.length.toLong())
    }

    private fun validateInlineMetadata(value: JsonValue.Object, payload: InlinePayload) {
        val declaredMime = savedText(value, "mimeType") ?: chatAttachmentFailure("ATTACHMENT_FORMAT")
        if (!payload.mime.equals(declaredMime, ignoreCase = true) || !inlineStatusMatches(value) ||
            !inlineSizeMatches(value, payload)
        ) {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
    }

    private fun inlineStatusMatches(value: JsonValue.Object): Boolean = savedText(value, "status")?.let { it == "ready" } ?: true

    private fun inlineSizeMatches(value: JsonValue.Object, payload: InlinePayload): Boolean {
        val declaredSize = savedSize(value) ?: return true
        if (declaredSize == 0L && replayTextMime(payload.mime)) return true
        val actualSize = payload.bytes.size.toLong()
        val estimatedSize = payload.encodedPayloadLength * 3L / 4L
        return declaredSize == actualSize || declaredSize == estimatedSize
    }

    private fun declaresReadyAttachment(value: JsonValue.Object): Boolean =
        !savedText(value, "id").isNullOrBlank() && !savedText(value, "name").isNullOrBlank() &&
            !savedText(value, "mimeType").isNullOrBlank() && savedText(value, "status") == "ready"

    private fun savedResourceId(value: JsonValue.Object): ResourceId? = when (val field = value["resourceId"]) {
        null -> null

        is JsonValue.Text -> ResourceId.parse(
            field.value.takeIf(String::isNotBlank)
                ?: chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED"),
        )

        else -> chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
    }

    private fun savedText(value: JsonValue.Object, key: String): String? = when (val field = value[key]) {
        null, JsonValue.Null -> null
        is JsonValue.Text -> field.value
        else -> chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
    }

    private fun savedSize(value: JsonValue.Object): Long? = when (val field = value["size"]) {
        null, JsonValue.Null -> null

        is JsonValue.Number -> field.asLongOrNull()?.takeIf { it >= 0 }
            ?: chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")

        else -> chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
    }

    private fun savedStoragePath(value: JsonValue.Object): String? {
        val path = value["storagePath"] ?: value["storage_path"] ?: return null
        return (path as? JsonValue.Text)?.value ?: chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
    }

    private fun validateSavedHash(value: JsonValue.Object, expected: String) {
        val declared = listOf("content_hash", "contentHash", "sha256").mapNotNull { key -> savedText(value, key) }.distinct()
        if (declared.any { it != expected }) chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
    }

    private fun localReference(plan: ChatGenerationPlan, attachmentId: String, name: String, sha256: String): DraftAttachmentReference {
        val identity = Digests.sha256HexUtf8("${plan.request.sessionId}\u0000${plan.user.id}\u0000$attachmentId\u0000$sha256")
        val localId = "history_$identity"
        val resourceId = ResourceId.parse("chat-history:$identity")
        return DraftAttachmentReference(resourceId, localId, sha256, name)
    }

    private data class SavedAttachmentSource(
        val id: String?,
        val resourceId: ResourceId?,
        val row: SqlChatHistoryAttachment?,
        val storagePath: String?,
    )

    private data class ReplayedAttachment(
        val reference: DraftAttachmentReference,
        val history: MainChatHistoryAttachment? = null,
        val inlineSize: Long = 0,
    )

    private data class SavedAttachments(val options: ChatAttachmentOptions, val history: List<MainChatHistoryAttachment>)

    private companion object {
        const val ATTACHMENT_PATH_PREFIX = "active/chat_attachments/"
        const val INLINE_MAX_BYTES = 20L * 1024 * 1024
        val INLINE_DATA_URL = Regex("data:([^;,\\s]+/[^;,\\s]+);base64,([A-Za-z0-9+/]*={0,2})")
    }
}

private data class InlinePayload(val mime: String, val bytes: ByteArray, val encodedPayloadLength: Long)

private val INLINE_TEXT_MIME_TYPES = setOf("application/javascript", "application/json", "application/xml")

private fun replayTextMime(mime: String): Boolean =
    mime.startsWith("text/", ignoreCase = true) || mime.lowercase(Locale.ROOT) in INLINE_TEXT_MIME_TYPES
