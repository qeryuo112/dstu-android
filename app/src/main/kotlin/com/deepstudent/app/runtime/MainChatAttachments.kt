package com.deepstudent.app.runtime

import android.os.ParcelFileDescriptor
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.app.storage.MainStorageResources
import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.engines.pdf.PdfSessionFactory
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatAttachmentRecord
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.features.chat.backend.attachment.AttachmentPreparation
import com.deepstudent.features.chat.backend.attachment.BoundedAttachmentReader
import com.deepstudent.features.chat.backend.attachment.ChatAttachmentRead
import com.deepstudent.features.chat.backend.attachment.PdfTextExtractor
import com.deepstudent.features.chat.backend.attachment.PrepareChatAttachments
import com.deepstudent.features.chat.backend.attachment.PreparedAttachmentPart
import com.deepstudent.features.chat.backend.attachment.draftReference
import com.deepstudent.features.chat.backend.context.InjectedContext
import com.deepstudent.services.providers.api.ProviderMediaKind
import com.deepstudent.services.providers.api.ProviderMediaPart
import com.deepstudent.services.providers.api.ProviderMediaTurn
import com.deepstudent.services.providers.api.ResolvedProviderConfig
import com.deepstudent.services.resources.api.ChatAttachmentId
import com.deepstudent.services.resources.api.ChatAttachmentPath
import com.deepstudent.services.resources.data.assets.ChatAttachmentAssetWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.util.UUID

internal class MainChatAttachments(private val storage: MainStorageResources, files: MainDeepSeekFiles) {
    private val uploads = MainChatUploadPlan(storage.attachments, files)
    private val reader = BoundedAttachmentReader.overStreams(storage.attachmentStreams)
    private val asset = ChatAttachmentAssetWriter(storage.activeRoot, storage.attachmentStreams)
    private val prepare = PrepareChatAttachments(reader, ::pdfText)

    suspend fun prepare(options: ChatAttachmentOptions, target: ResolvedProviderConfig, taskId: TaskId): PreparedChatAttachments =
        stage(options, target, taskId, persistAssets = true).let { PreparedChatAttachments(it.text, it.sendMedia(), it.records) }

    suspend fun stage(
        options: ChatAttachmentOptions,
        target: ResolvedProviderConfig,
        taskId: TaskId,
        persistAssets: Boolean,
    ): StagedChatAttachments = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        try {
            val model = target.runtime.capabilities
            val upload = uploads.prepare(options, target, reader)
            val local = options.references.filterNot { it.attachmentId in upload?.sourceIds.orEmpty() }
            val parts = when (val result = prepare.prepare(local, model, INLINE_LIMIT)) {
                is AttachmentPreparation.Ready -> local.map { it.attachmentId }.zip(result.parts).toMap()
                is AttachmentPreparation.Rejected -> chatAttachmentFailure(result.code)
            }
            val records = if (persistAssets) options.references.map { materialize(it, parts[it.attachmentId], taskId) } else emptyList()
            val text = parts.values.filterIsInstance<PreparedAttachmentPart.Text>().map(::contextText)
            val media = parts.values.filterIsInstance<PreparedAttachmentPart.Media>().map { it.part }
            val wire = ProviderMediaTurn(media, capabilities = model).takeIf { media.isNotEmpty() }
            trace(taskId, "ready", started)
            StagedChatAttachments(text, wire, records) {
                val documents = upload?.send?.invoke().orEmpty()
                if (documents.isEmpty()) wire else ProviderMediaTurn(media, capabilities = model, uploadedDocuments = documents)
            }
        } catch (cancellation: CancellationException) {
            trace(taskId, "cancelled", started)
            throw cancellation
        } catch (failure: Exception) {
            trace(taskId, "rejected", started)
            throw failure
        }
    }

    private fun contextText(part: PreparedAttachmentPart.Text) =
        InjectedContext.FormattedBlock.Text("<attachment_text>\n${InjectedContext.escapeXmlContent(part.value)}\n</attachment_text>")

    private suspend fun materialize(
        reference: DraftAttachmentReference,
        part: PreparedAttachmentPart?,
        task: TaskId,
    ): ChatAttachmentRecord {
        val source = storage.attachments.resolve(reference.resourceId) ?: chatAttachmentFailure("ATTACHMENT_NOT_FOUND")
        if (source.deletedAt != null || source.id != reference.attachmentId || source.sha256 != reference.sha256) {
            chatAttachmentFailure("ATTACHMENT_REFERENCE_CHANGED")
        }
        val id = "att_${UUID.nameUUIDFromBytes("${task.value}:${source.id}".encodeToByteArray())}"
        val path = ChatAttachmentPath.build(ChatAttachmentId.parse(id), source.sha256)
        val mime = (part as? PreparedAttachmentPart.Media)?.part?.mediaType ?: source.mediaType
        asset.publish(source, path)
        return ChatAttachmentRecord(id, source.draftReference(), ProviderMediaKind.of(mime).wireName, mime, source.size, path.value)
    }

    private suspend fun pdfText(value: ChatAttachmentRead.Loaded): String? {
        val active = currentCoroutineContext()
        val temporary = Files.createTempFile(storage.activeRoot.toPath(), ".chat-pdf-", ".tmp").toFile()
        try {
            temporary.writeBytes(value.bytes)
            active.ensureActive()
            val extractor = PdfTextExtractor({
                ParcelFileDescriptor.open(temporary, ParcelFileDescriptor.MODE_READ_ONLY).use { PdfSessionFactory.open(it) }
            })
            return extractor.extractJoinedText(active::ensureActive)
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }

    private fun trace(task: TaskId, outcome: String, started: Long) {
        val fields = JsonValue.Object.Builder().put("owner", "chat/attachments").put("stage", "prepare").put("outcome", outcome)
            .put("duration_ms", (System.nanoTime() - started) / 1_000_000).build()
        runCatching { AndroidOperationLogger.log(LogRecord(LogLevel.INFO, "chat.attachment.prepare", taskId = task, fields = fields)) }
    }

    private companion object {
        const val INLINE_LIMIT = 20L * 1024 * 1024
    }
}

internal fun chatAttachmentFailure(code: String): Nothing =
    throw DstuException(DstuError.validation(code, "chat attachment could not be prepared"))

internal class PreparedChatAttachments(
    val text: List<InjectedContext.FormattedBlock.Text>,
    val media: ProviderMediaTurn?,
    val records: List<ChatAttachmentRecord>,
)

internal class StagedChatAttachments(
    val text: List<InjectedContext.FormattedBlock.Text>,
    val inlineMedia: ProviderMediaTurn?,
    val records: List<ChatAttachmentRecord>,
    val sendMedia: suspend () -> ProviderMediaTurn?,
)
