package com.deepstudent.features.chat.backend.attachment

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.services.engine.api.pdf.PdfFailure
import com.deepstudent.services.engine.api.pdf.PdfFailureCode
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStorage
import com.deepstudent.services.resources.api.AttachmentTimes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S3.13 supplement (JVM lane): a `PdfFailure` raised inside the PDF text
 * route must fold into a typed, sanitized `Rejected` row instead of tearing
 * down the whole preparation. Cancellation and unrelated bugs must stay
 * exceptions — never rejections. These tests are red against the original
 * candidate (which has no narrow catch) and green once the fix lands.
 */
class PrepareChatAttachmentsPdfFailureTest {
    private val textBytes = "笔记🙂".encodeToByteArray()
    private val pdfBytes = "%PDF-1.4\nsynthetic document\n%%EOF".encodeToByteArray()
    private val files = listOf(
        FileFixture("notes", "text/plain", textBytes),
        FileFixture("document", "application/pdf", pdfBytes),
    )
    private val reader = BoundedAttachmentReader { id, _, sink ->
        files.find { it.metadata.id == id }?.also { sink.write(it.bytes) }?.metadata
    }

    private var failure: PdfFailure? = null
    private val throwingPdf = AttachedPdfText { _ -> throw checkNotNull(failure) }

    private val prepare = PrepareChatAttachments(reader, pdf = throwingPdf)
    private val capabilities = ModelCapabilities(images = true, audio = true)

    @Test
    fun formatFailureRejectsThePdfRowWithoutPublishingEarlierText() = runTest {
        failure = PdfFailure(PdfFailureCode.FORMAT)
        val before = refs()
        val rejected = prepare.prepare(before, capabilities, batchBytes()) as AttachmentPreparation.Rejected
        // The failing row index stays 1 and the already-prepared text of row 0 is not published.
        assertEquals(AttachmentPreparation.Rejected(1, "ATTACHMENT_PDF_FORMAT"), rejected)
        assertEquals(before, refs())
    }

    @Test
    fun passwordFailureRejectsWithItsTypedCode() = runTest {
        failure = PdfFailure(PdfFailureCode.PASSWORD)
        val before = listOf(refs()[1])
        val rejected = prepare.prepare(before, capabilities, files[1].bytes.size.toLong()) as AttachmentPreparation.Rejected
        assertEquals(AttachmentPreparation.Rejected(0, "ATTACHMENT_PDF_PASSWORD"), rejected)
        assertEquals(before, refs().drop(1))
    }

    @Test
    fun everyPdfFailureCodeMapsToADistinctSanitizedCode() = runTest {
        val codes = PdfFailureCode.entries.map { code ->
            failure = PdfFailure(code)
            val rejected = prepare.prepare(listOf(refs()[1]), capabilities, files[1].bytes.size.toLong()) as AttachmentPreparation.Rejected
            assertEquals(0, rejected.index)
            rejected.code
        }
        assertEquals(PdfFailureCode.entries.map { "ATTACHMENT_PDF_${it.name}" }, codes)
        assertEquals(codes.size, codes.distinct().size)
        codes.forEach { code -> assertTrue(code, code.none { it !in 'A'..'Z' && it != '_' }) }
    }

    @Test
    fun cancellationInsidePdfExtractionIsNeverFoldedIntoARejection() = runTest {
        val cancelInsidePdf = PrepareChatAttachments(
            reader,
            pdf = AttachedPdfText { _ -> throw CancellationException("second page checkpoint") },
        )
        val outcome = runCatching { cancelInsidePdf.prepare(refs(), capabilities, batchBytes()) }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    @Test
    fun unrelatedEngineBugsPropagateInsteadOfBecomingRejections() = runTest {
        val bugInsidePdf = PrepareChatAttachments(
            reader,
            pdf = AttachedPdfText { _ -> throw IllegalStateException("engine bug") },
        )
        val outcome = runCatching { bugInsidePdf.prepare(refs(), capabilities, batchBytes()) }
        assertTrue(outcome.exceptionOrNull() is IllegalStateException)
    }

    private fun refs() = files.map { it.metadata.draftReference() }

    private fun batchBytes() = files.sumOf { it.bytes.size }.toLong()

    private class FileFixture(val id: String, mediaType: String, val bytes: ByteArray) {
        val metadata = AttachmentMetadata(
            id,
            ResourceId.parse("res_$id"),
            id,
            mediaType,
            AttachmentStorage(bytes.size.toLong(), Digests.sha256Hex(bytes), null),
            AttachmentTimes("t", "t", null),
        )
    }
}
