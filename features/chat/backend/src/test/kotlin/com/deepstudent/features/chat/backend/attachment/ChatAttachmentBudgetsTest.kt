package com.deepstudent.features.chat.backend.attachment

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.services.engine.api.pdf.PdfGlyph
import com.deepstudent.services.engine.api.pdf.PdfPageInfo
import com.deepstudent.services.engine.api.pdf.PdfPageText
import com.deepstudent.services.engine.api.pdf.PdfPoint
import com.deepstudent.services.engine.api.pdf.PdfRasterSize
import com.deepstudent.services.engine.api.pdf.PdfSession
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStorage
import com.deepstudent.services.resources.api.AttachmentTimes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAttachmentBudgetsTest {
    @Test
    fun purposesAndLimitsMatchTheFrozenContract() {
        for (name in listOf("doc.pdf", "photo.JPG", "lesson.pptx")) {
            assertEquals("rich_layout_recognition", ChatAttachmentBudgets.deepseekDocumentPurpose(name))
        }
        for (name in listOf("notes.md", "data.csv", "book.epub")) {
            assertEquals("user_data", ChatAttachmentBudgets.deepseekDocumentPurpose(name))
        }
        assertNull(ChatAttachmentBudgets.deepseekDocumentPurpose("archive.zip"))
        assertEquals(32L * 1024 * 1024, ChatAttachmentBudgets.purposeMaxBytes("user_data"))
        assertEquals(100L * 1024 * 1024, ChatAttachmentBudgets.purposeMaxBytes("rich_layout_recognition"))
    }

    @Test
    fun gateRequiresExplicitConfigurationAndAnOfficialResponsesOrigin() {
        assertTrue(DeepSeekFilesGate.gate(target(), "doc.pdf") is DeepSeekFilesGate.Gate.Allowed)
        assertTrue(
            DeepSeekFilesGate.gate(target().copy(baseUrl = "https://api.deepseek.com/v1"), "doc.pdf") is DeepSeekFilesGate.Gate.Allowed,
        )
        assertTrue(DeepSeekFilesGate.gate(target(enabled = false), "doc.pdf") is DeepSeekFilesGate.Gate.Unavailable)
        assertTrue(DeepSeekFilesGate.gate(target(), "bad\r\nname.pdf") is DeepSeekFilesGate.Gate.Rejected)
        for (url in listOf("http://api.deepseek.com", "https://api.deepseek.com.example", "https://api.deepseek.com:444")) {
            assertFalse(DeepSeekFilesGate.officialResponses(url, "deepseek-flash", ProviderProtocol.OPENAI_RESPONSES))
        }
    }
}

class PdfTextExtractorTest {
    @Test
    fun joinedTextKeepsPageOrderAndClosesTheSession() {
        val session = FakeSession(listOf("first page", "second", ""))
        val extractor = PdfTextExtractor({ session })
        assertEquals("first page\n\nsecond", extractor.extractJoinedText())
        assertTrue(session.closed)
        assertNull(PdfTextExtractor({ FakeSession(listOf(" \t")) }).extractJoinedText())
    }

    @Test
    fun pageAndCancellationLimitsCloseEvenOnFailure() {
        val pageLimited = FakeSession(listOf("one", "two", "three"))
        assertEquals(listOf("one", "two"), PdfTextExtractor({ pageLimited }, pageLimit = 2).extractPages())
        assertTrue(pageLimited.closed)
        val cancelled = FakeSession(listOf("one", "two"))
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            PdfTextExtractor({ cancelled }).extractJoinedText {
                if (cancelled.reads > 0) throw kotlinx.coroutines.CancellationException("stop")
            }
        }
        assertTrue(cancelled.closed)
        assertEquals(1, cancelled.reads)
    }

    private class FakeSession(private val pages: List<String>) : PdfSession {
        var closed = false
        var reads = 0
        override fun close() {
            closed = true
        }
        override fun pageCount() = pages.size
        override fun pageInfo(page: Int) = PdfPageInfo(612f, 792f, 0)
        override fun text(page: Int): PdfPageText {
            reads++
            return PdfPageText(pages[page].codePoints().toArray().map { PdfGlyph(it, null) })
        }
        override fun render(page: Int, size: PdfRasterSize) = error("text-only fixture")
        override fun pageToPixel(page: Int, size: PdfRasterSize, point: PdfPoint) = error("text-only fixture")
    }
}

class DeepSeekDocumentUploaderTest {
    private val pdf = "%PDF-1.4\nsynthetic document\n%%EOF".encodeToByteArray()
    private val ref = ChatAttachmentRef("att-fixture", Digests.sha256Hex(pdf), "lesson.pdf")
    private val reader = BoundedAttachmentReader { id, _, sink ->
        check(id == ref.durableId)
        sink.write(pdf)
        AttachmentMetadata(
            id,
            ResourceId.parse("res_fixture"),
            ref.fileName,
            "application/pdf",
            AttachmentStorage(pdf.size.toLong(), ref.sha256, null),
            AttachmentTimes("t", "t", null),
        )
    }

    @Test
    fun optOutCountBudgetAndReferenceChangesNeverSendBytes() = runTest {
        val uploader = DeepSeekDocumentUploader(reader, DeepSeekFilesTransport { _, _, _ -> error("unexpected upload") })
        val disabled = plan().copy(target = target(enabled = false))
        assertTrue(uploader.uploadAll(disabled) is DeepSeekDocumentUploader.UploadBatch.Failed)
        val many = plan().copy(refs = List(21) { ref })
        assertEquals(DeepSeekFilesGate.CODE_TOO_MANY, (uploader.uploadAll(many) as DeepSeekDocumentUploader.UploadBatch.Failed).code)
        val changed = plan().copy(refs = listOf(ref.copy(sha256 = "0".repeat(64))))
        assertEquals(BoundedAttachmentReader.CODE_HASH, (uploader.uploadAll(changed) as DeepSeekDocumentUploader.UploadBatch.Failed).code)
    }

    @Test
    fun fileIdsAreReusedOnlyForTheSameVerifiedBinding() = runTest {
        var calls = 0
        val uploader = DeepSeekDocumentUploader(
            reader,
            DeepSeekFilesTransport { _, _, _ ->
                calls++
                "file-api-fresh"
            },
        )
        val first = plan().copy(reuse = mapOf(ReuseKey("cfg-1", ref.sha256) to "file-api-reused"))
        val reused = uploader.uploadAll(first) as DeepSeekDocumentUploader.UploadBatch.Completed
        assertEquals("file-api-reused", reused.providerFileIds[ref.durableId])
        assertEquals(0, calls)
        val fresh = uploader.uploadAll(
            first.copy(target = target().copy(configId = "cfg-2")),
        ) as DeepSeekDocumentUploader.UploadBatch.Completed
        assertEquals("file-api-fresh", fresh.providerFileIds[ref.durableId])
        assertEquals(1, calls)
    }

    @Test
    fun cancellationDuringUploadDoesNotReturnAReceiptOrTouchTheSource() = runTest {
        val ready = CompletableDeferred<Unit>()
        val uploader = DeepSeekDocumentUploader(
            reader,
            DeepSeekFilesTransport { _, _, _ ->
                ready.complete(Unit)
                awaitCancellation()
            },
        )
        val upload = async { uploader.uploadAll(plan()) }
        ready.await()
        upload.cancelAndJoin()
        assertTrue(upload.isCancelled)
        assertEquals(ref.sha256, (reader.readBounded(ref.durableId, 1024) as ChatAttachmentRead.Loaded).sha256)
    }

    private fun plan(expiresAfterSeconds: Long? = null) =
        DeepSeekDocumentUploader.Plan(target(), listOf(ref), expiresAfterSeconds = expiresAfterSeconds)
}

private fun target(enabled: Boolean = true) = DeepSeekUploadTarget(
    "https://api.deepseek.com",
    "deepseek-flash",
    ProviderProtocol.OPENAI_RESPONSES,
    "cfg-1",
    enabled,
)
