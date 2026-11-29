package com.deepstudent.features.chat.backend.attachment

import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.services.engine.api.pdf.PdfFailure
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ProviderMediaPart
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStreams
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.util.Base64
import java.util.Collections

fun AttachmentMetadata.draftReference() = DraftAttachmentReference(resourceId, id, sha256, name)

class ImportChatAttachment(private val storage: AttachmentStreams) {
    /** The input is borrowed, following the resource stream contract. */
    suspend fun import(request: StreamAttachmentRequest, input: InputStream): DraftAttachmentReference =
        storage.createStream(request, input).draftReference()
}

sealed interface PreparedAttachmentPart {
    data class Text(val value: String) : PreparedAttachmentPart {
        override fun toString(): String = "PreparedAttachmentPart.Text(redacted)"
    }

    data class Media(val part: ProviderMediaPart) : PreparedAttachmentPart
}

sealed interface AttachmentPreparation {
    class Ready(parts: Collection<PreparedAttachmentPart>) : AttachmentPreparation {
        val parts: List<PreparedAttachmentPart> = Collections.unmodifiableList(ArrayList(parts))
    }

    data class Rejected(val index: Int, val code: String) : AttachmentPreparation
}

/** Runs only the selected local PDF text route; its owner binds the existing PdfSession. */
fun interface AttachedPdfText {
    suspend fun extract(attachment: ChatAttachmentRead.Loaded): String?
}

/**
 * One candidate use case for explicit, ordered text/image/audio input from
 * durable references.
 *
 * A real [PdfFailure] from the local PDF text route folds into a typed,
 * sanitized rejection for that row (`ATTACHMENT_PDF_<PdfFailureCode.name>`);
 * it carries no document contents, paths or passwords. Exactly that failure
 * type is caught, only around the per-row preparation. `CancellationException`
 * and any other exception still propagate instead of becoming rejections.
 */
class PrepareChatAttachments(private val reader: BoundedAttachmentReader, private val pdf: AttachedPdfText? = null) {
    suspend fun prepare(references: List<DraftAttachmentReference>, model: ModelCapabilities, totalBytes: Long): AttachmentPreparation {
        if (references.size > ChatAttachmentBudgets.MAX_FILES_PER_REQUEST || totalBytes !in 0..MAX_INLINE_BATCH_BYTES) {
            return AttachmentPreparation.Rejected(0, BoundedAttachmentReader.CODE_BUDGET)
        }
        val ordered = references.toList()
        val output = mutableListOf<PreparedAttachmentPart>()
        var remaining = totalBytes
        for ((index, ref) in ordered.withIndex()) {
            currentCoroutineContext().ensureActive()
            val read = reader.readBounded(ref.attachmentId, remaining)
            if (read is ChatAttachmentRead.Failed) return AttachmentPreparation.Rejected(index, read.code)
            val loaded = read as ChatAttachmentRead.Loaded
            if (!matches(ref, loaded)) return AttachmentPreparation.Rejected(index, "ATTACHMENT_REFERENCE_CHANGED")
            val part = try {
                preparePart(loaded, model)
            } catch (failure: PdfFailure) {
                return AttachmentPreparation.Rejected(index, rejectedPdfCode(failure))
            } ?: return AttachmentPreparation.Rejected(index, "ATTACHMENT_INPUT_UNAVAILABLE")
            remaining -= loaded.metadata.size
            output += part
        }
        currentCoroutineContext().ensureActive()
        return AttachmentPreparation.Ready(output)
    }

    /** Typed by [PdfFailure]'s own code enum, so every native failure stays distinguishable and content-free. */
    private fun rejectedPdfCode(failure: PdfFailure): String = "ATTACHMENT_PDF_${failure.code.name}"

    private suspend fun preparePart(value: ChatAttachmentRead.Loaded, model: ModelCapabilities): PreparedAttachmentPart? {
        val media = value.sniffed
        return when {
            media == SniffedMediaFormat.PDF -> if (model.text) pdf?.extract(value)?.let { PreparedAttachmentPart.Text(it) } else null
            media == null -> if (model.text && isText(value.metadata.mediaType)) text(value) else null
            allowsMedia(media, model) -> binary(value, media)
            else -> null
        }
    }

    private fun text(value: ChatAttachmentRead.Loaded) = StrictUtf8.decode(value.bytes)?.let { PreparedAttachmentPart.Text(it) }

    private fun binary(value: ChatAttachmentRead.Loaded, media: SniffedMediaFormat): PreparedAttachmentPart.Media {
        val bytes = value.bytes
        return PreparedAttachmentPart.Media(
            ProviderMediaPart(
                media,
                bytes,
                Base64.getEncoder().encodeToString(bytes),
                value.metadata.id,
                value.sha256,
                value.metadata.size,
            ),
        )
    }

    private fun matches(ref: DraftAttachmentReference, value: ChatAttachmentRead.Loaded): Boolean =
        ref.resourceId == value.metadata.resourceId && ref.attachmentId == value.metadata.id && ref.sha256 == value.sha256

    private fun allowsMedia(media: SniffedMediaFormat, model: ModelCapabilities): Boolean =
        if (media.mediaType.startsWith("image/")) model.images else model.audio

    private fun isText(mime: String) = mime.startsWith("text/", ignoreCase = true) || mime.lowercase() in TEXT_TYPES

    private companion object {
        const val MAX_INLINE_BATCH_BYTES = 20L * 1024 * 1024
        val TEXT_TYPES = setOf("application/javascript", "application/json", "application/xml")
    }
}
