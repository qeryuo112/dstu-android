package com.deepstudent.app.runtime.attachments

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.engines.pdf.PdfSessionFactory
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.features.chat.backend.attachment.AttachedPdfText
import com.deepstudent.features.chat.backend.attachment.AttachmentPreparation
import com.deepstudent.features.chat.backend.attachment.AttachmentReferenceResolver
import com.deepstudent.features.chat.backend.attachment.BoundedAttachmentReader
import com.deepstudent.features.chat.backend.attachment.ChatAttachmentRead
import com.deepstudent.features.chat.backend.attachment.PdfTextExtractor
import com.deepstudent.features.chat.backend.attachment.PrepareChatAttachments
import com.deepstudent.features.chat.backend.attachment.PreparedAttachmentPart
import com.deepstudent.features.chat.backend.attachment.draftReference
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.engine.api.pdf.PdfFailure
import com.deepstudent.services.engine.api.pdf.PdfFailureCode
import com.deepstudent.services.engine.api.pdf.PdfSession
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentVerification
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.backend.AttachmentService
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/**
 * S3.13 supplement: the locked PDFium fixtures run across
 * [PrepareChatAttachments] over the real cache SQLite migration VFS. The
 * FORMAT/PASSWORD tests are red against the original candidate (no narrow
 * catch, so the raw [PdfFailure] escapes) and green once the typed,
 * sanitized rejection codes land. bug_1229106/bug_420508260 stay green in
 * both versions to prove the real native route itself works.
 */
@RunWith(AndroidJUnit4::class)
class S313PdfPrepareSupplementDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = Files.createTempDirectory(context.cacheDir.toPath(), "s313pdfprepare_").toFile()
    private val route = RealPdfRoute(root)
    private val capabilities = ModelCapabilities(images = true, audio = true)

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun corruptBodyPdfRejectsItsRowWithoutPublishingEarlierText(): Unit = runBlocking {
        val textBytes = "固定文本🙂\n".encodeToByteArray()
        val corruptBytes = fixtureBytes("corrupt-body.pdf")
        database().use { database ->
            val service = attachments(database)
            val rows = listOf(
                saved(service, "notes.txt", "text/plain", textBytes),
                saved(service, "broken.pdf", "application/pdf", corruptBytes),
            )
            val refs = references(service, rows)
            val rejected = prepare(service).prepare(refs, capabilities, totalBytes(rows))
                as AttachmentPreparation.Rejected
            assertEquals(AttachmentPreparation.Rejected(1, "ATTACHMENT_PDF_FORMAT"), rejected)
            assertSourcesAndDraftReferencesUnchanged(service, refs, rows)
            assertTrue("the failing row never opened a session", route.sessions.isEmpty())
        }
        route.assertTempFilesReleased()
    }

    @Test
    fun encryptedPdfRejectsWithTheTypedPasswordCode(): Unit = runBlocking {
        val textBytes = "固定文本🙂\n".encodeToByteArray()
        val encryptedBytes = fixtureBytes("encrypted.pdf")
        database().use { database ->
            val service = attachments(database)
            val rows = listOf(
                saved(service, "notes.txt", "text/plain", textBytes),
                saved(service, "locked.pdf", "application/pdf", encryptedBytes),
            )
            val refs = references(service, rows)
            val rejected = prepare(service).prepare(refs, capabilities, totalBytes(rows))
                as AttachmentPreparation.Rejected
            assertEquals(AttachmentPreparation.Rejected(1, "ATTACHMENT_PDF_PASSWORD"), rejected)
            assertSourcesAndDraftReferencesUnchanged(service, refs, rows)
            assertTrue("the failing row never opened a session", route.sessions.isEmpty())
        }
        route.assertTempFilesReleased()
    }

    @Test
    fun pdfWithoutTextLayerDoesNotInventTextAndRejectsItsRow(): Unit = runBlocking {
        val textBytes = "固定文本🙂\n".encodeToByteArray()
        val rotatedBytes = fixtureBytes("bug_1229106.pdf")
        database().use { database ->
            val service = attachments(database)
            val rows = listOf(
                saved(service, "notes.txt", "text/plain", textBytes),
                saved(service, "rotated.pdf", "application/pdf", rotatedBytes),
            )
            val refs = references(service, rows)
            val rejected = prepare(service).prepare(refs, capabilities, totalBytes(rows))
                as AttachmentPreparation.Rejected
            assertEquals(AttachmentPreparation.Rejected(1, "ATTACHMENT_INPUT_UNAVAILABLE"), rejected)
            assertSourcesAndDraftReferencesUnchanged(service, refs, rows)
            // The real Pdfium session opened for the row and was closed again by the extractor.
            assertEquals(1, route.sessions.size)
            route.assertSessionClosed()
        }
        route.assertTempFilesReleased()
    }

    @Test
    fun validPdfJoinsNativeTextInDraftOrder(): Unit = runBlocking {
        val textBytes = "固定文本🙂\n".encodeToByteArray()
        val chineseBytes = fixtureBytes("bug_420508260.pdf")
        database().use { database ->
            val service = attachments(database)
            val rows = listOf(
                saved(service, "notes.txt", "text/plain", textBytes),
                saved(service, "chinese.pdf", "application/pdf", chineseBytes),
            )
            val refs = references(service, rows)
            val ready = prepare(service).prepare(refs, capabilities, totalBytes(rows))
                as AttachmentPreparation.Ready
            assertEquals(PreparedAttachmentPart.Text("固定文本🙂\n"), ready.parts[0])
            assertEquals(PreparedAttachmentPart.Text("What is 我的 favorite 食物?"), ready.parts[1])
            assertEquals(2, ready.parts.size)
            assertEquals(1, route.sessions.size)
            route.assertSessionClosed()
        }
        route.assertTempFilesReleased()
    }

    private fun prepare(service: AttachmentService) = PrepareChatAttachments(BoundedAttachmentReader.overStreams(service), pdf = route)

    private suspend fun references(service: AttachmentService, rows: List<SavedRow>): List<DraftAttachmentReference> = rows.map { row ->
        checkNotNull(AttachmentReferenceResolver(service).resolveByResource(row.metadata.resourceId.value)).draftReference()
    }

    private suspend fun assertSourcesAndDraftReferencesUnchanged(
        service: AttachmentService,
        refs: List<DraftAttachmentReference>,
        rows: List<SavedRow>,
    ) {
        assertEquals(
            refs,
            rows.map { row ->
                checkNotNull(service.get(row.metadata.id)).metadata.draftReference()
            },
        )
        rows.forEach { row ->
            val content = checkNotNull(service.get(row.metadata.id))
            assertEquals(row.metadata, content.metadata)
            assertArrayEquals(row.bytes, content.bytes)
            assertEquals(AttachmentVerification.VALID, service.verify(row.metadata.id))
        }
    }

    private suspend fun saved(service: AttachmentService, name: String, mediaType: String, content: ByteArray): SavedRow = SavedRow(
        service.createStream(StreamAttachmentRequest(name, mediaType, content.size.toLong()), content.inputStream()),
        content,
    )

    private fun totalBytes(rows: List<SavedRow>) = rows.sumOf { it.bytes.size }.toLong()

    private fun fixtureBytes(name: String): ByteArray = instrumentation.context.assets.open(name).use { it.readBytes() }

    private fun database() = DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, BundledMigrationSource(context))

    private fun attachments(database: SqlDatabase) =
        AttachmentService(SqlAttachmentRepository(database, root.resolve("vfs_blobs"), SystemWallClock))

    private class SavedRow(val metadata: AttachmentMetadata, val bytes: ByteArray)

    /** The real production route: verified bytes land in a temp file and open through [PdfSessionFactory]. */
    private class RealPdfRoute(private val root: File) : AttachedPdfText {
        val sessions = mutableListOf<PdfSession>()
        val tempFiles = mutableListOf<File>()
        private var sequence = 0

        override suspend fun extract(attachment: ChatAttachmentRead.Loaded): String? {
            val file = File(root, "doc-${sequence++}.pdf")
            tempFiles += file
            try {
                attachment.bytes.inputStream().use { input -> file.outputStream().use { input.copyTo(it) } }
                return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { borrowed ->
                    val session = PdfSessionFactory.open(borrowed)
                    sessions += session
                    PdfTextExtractor({ session }).extractJoinedText()
                }
            } finally {
                // Outside the borrowed PFD's use{}: a released descriptor means the
                // temp file can be unlinked here, and the test asserts it is gone.
                file.delete()
            }
        }

        fun assertSessionClosed() {
            val session = checkNotNull(sessions.lastOrNull())
            try {
                session.pageCount()
                fail("finished extraction must close the real session")
            } catch (failure: PdfFailure) {
                assertEquals(PdfFailureCode.CLOSED, failure.code)
            }
        }

        fun assertTempFilesReleased() {
            tempFiles.forEach { file -> assertTrue("temp file released: $file", !file.exists()) }
        }
    }
}
