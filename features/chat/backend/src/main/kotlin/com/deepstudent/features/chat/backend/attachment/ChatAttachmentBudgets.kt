package com.deepstudent.features.chat.backend.attachment

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStreams
import com.deepstudent.services.resources.api.Attachments
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

internal typealias SniffedMediaFormat = com.deepstudent.services.providers.api.SniffedMediaFormat

sealed interface ChatAttachmentRead {
    class Loaded internal constructor(
        val metadata: AttachmentMetadata,
        private val payload: ByteArray,
        val sha256: String,
        val sniffed: com.deepstudent.services.providers.api.SniffedMediaFormat?,
        val declaredIsImage: Boolean,
    ) : ChatAttachmentRead {
        val bytes: ByteArray get() = payload.copyOf()
        override fun toString(): String = "ChatAttachmentRead.Loaded(size=${payload.size})"
    }

    data class Failed(val code: String, val message: String) : ChatAttachmentRead {
        override fun toString(): String = "ChatAttachmentRead.Failed(code=$code)"
    }
}

object ChatAttachmentBudgets {
    const val MAX_FILES_PER_REQUEST = 20
    const val USER_DATA_MAX_BYTES = 32L * 1024 * 1024
    const val RICH_LAYOUT_MAX_BYTES = 100L * 1024 * 1024
    const val HARD_MAX_BYTES = RICH_LAYOUT_MAX_BYTES

    fun deepseekDocumentPurpose(name: String): String? {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            RICH_LAYOUT_EXTENSION.containsMatchIn(lower) -> "rich_layout_recognition"
            USER_DATA_EXTENSION.containsMatchIn(lower) -> "user_data"
            else -> null
        }
    }

    fun purposeMaxBytes(purpose: String): Long? = when (purpose) {
        "rich_layout_recognition" -> RICH_LAYOUT_MAX_BYTES
        "user_data" -> USER_DATA_MAX_BYTES
        else -> null
    }

    private val RICH_LAYOUT_EXTENSION = Regex("\\.(pdf|docx?|pptx?|png|jpe?g|webp|gif|bmp|tiff?)$")
    private val USER_DATA_EXTENSION =
        Regex("\\.(txt|md|csv|tsv|json|xlsx?|epub|mobi|html?|xml|ya?ml|js|jsx|ts|tsx|py|java|go|rs|c|cpp|h|sql|sh|log)$")
}

object StrictUtf8 {
    fun check(bytes: ByteArray): Boolean = decode(bytes) != null

    fun decode(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }
}

/** Bounded stream staging; no partial bytes escape on failure or cancellation. */
class BoundedAttachmentReader(private val copyTo: suspend (String, Boolean, OutputStream) -> AttachmentMetadata?) {
    suspend fun readBounded(durableId: String, maxBytes: Long, cancel: () -> Unit = {}): ChatAttachmentRead {
        val context = currentCoroutineContext()
        context.ensureActive()
        cancel()
        if (maxBytes !in 0..ChatAttachmentBudgets.HARD_MAX_BYTES) return budgetFailure()
        val buffer = ByteArrayOutputStream(minOf(maxBytes, INITIAL_CAPACITY).toInt())
        val sink = SizeCappedBuffer(buffer, maxBytes) {
            context.ensureActive()
            cancel()
        }
        val metadata = try {
            copyTo(durableId, false, sink)
        } catch (_: BoundedOverflow) {
            return budgetFailure()
        } catch (failure: DstuException) {
            if (failure.error.code == "ATTACHMENT_CORRUPT") return hashFailure()
            throw failure
        } ?: return ChatAttachmentRead.Failed(CODE_NOT_FOUND, "attachment not found")
        context.ensureActive()
        cancel()
        return verify(metadata, buffer.toByteArray())
    }

    private fun verify(metadata: AttachmentMetadata, bytes: ByteArray): ChatAttachmentRead {
        if (bytes.size.toLong() != metadata.size) return ChatAttachmentRead.Failed(CODE_SIZE, "attachment size mismatch")
        val actual = Digests.sha256Hex(bytes)
        if (actual != metadata.sha256) return hashFailure()
        val sniffed = SniffedMediaFormat.sniff(bytes)
        val declaredIsImage = metadata.mediaType.trim().startsWith("image/", ignoreCase = true)
        if (declaredIsImage && sniffed?.mediaType?.startsWith("image/") != true) {
            return ChatAttachmentRead.Failed(CODE_SNIFF, "attachment format mismatch")
        }
        return ChatAttachmentRead.Loaded(metadata, bytes, actual, sniffed, declaredIsImage)
    }

    internal class SizeCappedBuffer(
        private val buffer: ByteArrayOutputStream,
        private val cap: Long,
        private val checkpoint: () -> Unit = {},
    ) : OutputStream() {
        private var total = 0L

        override fun write(value: Int) {
            reserve(1)
            buffer.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            reserve(length)
            buffer.write(bytes, offset, length)
        }

        private fun reserve(length: Int) {
            checkpoint()
            if (length.toLong() > cap - total) throw BoundedOverflow()
            total += length
        }
    }

    private class BoundedOverflow : Exception()

    companion object {
        private const val INITIAL_CAPACITY = 64L * 1024
        const val CODE_NOT_FOUND = "ATTACHMENT_NOT_FOUND"
        const val CODE_BUDGET = "ATTACHMENT_BUDGET"
        const val CODE_SIZE = "ATTACHMENT_SIZE"
        const val CODE_HASH = "ATTACHMENT_HASH"
        const val CODE_SNIFF = "ATTACHMENT_FORMAT"

        private fun budgetFailure() = ChatAttachmentRead.Failed(CODE_BUDGET, "attachment budget exceeded")
        private fun hashFailure() = ChatAttachmentRead.Failed(CODE_HASH, "attachment hash mismatch")

        fun overStreams(streams: AttachmentStreams): BoundedAttachmentReader =
            BoundedAttachmentReader { id, includeDeleted, sink -> streams.copyTo(id, sink, includeDeleted) }
    }
}

class AttachmentReferenceResolver(private val attachments: Attachments) {
    suspend fun resolveByResource(resourceId: String): AttachmentMetadata? =
        attachments.resolve(ResourceId.parse(resourceId))?.takeIf { it.deletedAt == null }
}
