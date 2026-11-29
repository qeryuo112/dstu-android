package com.deepstudent.app.runtime.attachments

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.engines.pdf.PdfSessionFactory
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.features.chat.backend.attachment.AttachedPdfText
import com.deepstudent.features.chat.backend.attachment.AttachmentReferenceResolver
import com.deepstudent.features.chat.backend.attachment.BoundedAttachmentReader
import com.deepstudent.features.chat.backend.attachment.ChatAttachmentRead
import com.deepstudent.features.chat.backend.attachment.PdfTextExtractor
import com.deepstudent.features.chat.backend.attachment.PrepareChatAttachments
import com.deepstudent.features.chat.backend.attachment.draftReference
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.engine.api.pdf.PdfFailure
import com.deepstudent.services.engine.api.pdf.PdfFailureCode
import com.deepstudent.services.engine.api.pdf.PdfPageText
import com.deepstudent.services.engine.api.pdf.PdfSession
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.resources.api.AttachmentVerification
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.backend.AttachmentService
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileDescriptor
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * S3.13 supplement: a real child job is cancelled at the second-page
 * checkpoint through `ensureActive()`, using the real [PdfSessionFactory]
 * session over VFS bytes. Evidence checked: page 0 was actually read, page 1
 * never was, the real session is CLOSED afterwards, the borrowed descriptor
 * and temp file are released, and the source row plus draft references stay
 * untouched with no partial preparation published.
 */
@RunWith(AndroidJUnit4::class)
class S313PdfCancelDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = Files.createTempDirectory(context.cacheDir.toPath(), "s313pdfcancel_").toFile()

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun cancellingAtTheSecondPageCheckpointKeepsTheSourceAndClosesTheRealSession(): Unit = runBlocking {
        val bytes = fixtureBytes("bug_1229106.pdf")
        val route = SecondPageCancelRoute(root)
        database().use { database ->
            val service = attachments(database)
            val saved = service.createStream(
                StreamAttachmentRequest("rotated.pdf", "application/pdf", bytes.size.toLong()),
                bytes.inputStream(),
            )
            val refs = listOf(
                checkNotNull(AttachmentReferenceResolver(service).resolveByResource(saved.resourceId.value)).draftReference(),
            )
            val prepare = PrepareChatAttachments(BoundedAttachmentReader.overStreams(service), pdf = route)
            coroutineScope {
                val deferred = async { prepare.prepare(refs, ModelCapabilities(), saved.size) }
                val failure = runCatching { deferred.await() }.exceptionOrNull()
                assertTrue("expected cancellation, got $failure", failure is CancellationException)
                assertTrue("the real child job is cancelled", deferred.isCancelled)
            }
            // Second-page checkpoint: the hook ran twice, page 0 was actually read, page 1 never was.
            assertEquals(2, route.checkpoints.get())
            assertEquals(listOf(0), route.readPages)
            // The real Pdfium session was closed by the extractor despite the cancellation.
            route.assertSessionClosed()
            // Borrowed descriptor and temp file released; nothing was published.
            assertTrue("borrowed descriptor closed", route.borrowedClosed)
            assertFalse("borrowed FileDescriptor released", checkNotNull(route.borrowedDescriptor).valid())
            route.assertTempFilesReleased()
            // Source, metadata and draft references untouched.
            val content = checkNotNull(service.get(saved.id))
            assertArrayEquals(bytes, content.bytes)
            assertEquals(saved, content.metadata)
            assertEquals(AttachmentVerification.VALID, service.verify(saved.id))
            assertEquals(refs, listOf(content.metadata.draftReference()))
        }
    }

    private fun fixtureBytes(name: String): ByteArray = instrumentation.context.assets.open(name).use { it.readBytes() }

    private fun database() = DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, BundledMigrationSource(context))

    private fun attachments(database: SqlDatabase) =
        AttachmentService(SqlAttachmentRepository(database, root.resolve("vfs_blobs"), SystemWallClock))

    /**
     * Real route: verified bytes go to a temp file, open through
     * [PdfSessionFactory], and the checkpoint hook cancels the calling child
     * job via `ensureActive()` on the second page. Cleanup happens in
     * `finally` blocks outside the borrowed descriptor's `use{}`.
     */
    private class SecondPageCancelRoute(private val root: File) : AttachedPdfText {
        val checkpoints = AtomicInteger()
        val readPages = mutableListOf<Int>()
        val tempFiles = mutableListOf<File>()
        var borrowedClosed = false
            private set
        var borrowedDescriptor: FileDescriptor? = null
            private set
        private var sequence = 0
        private var session: PdfSession? = null
        private var caller: CoroutineContext? = null

        override suspend fun extract(attachment: ChatAttachmentRead.Loaded): String? {
            caller = currentCoroutineContext()
            val file = File(root, "doc-${sequence++}.pdf")
            tempFiles += file
            try {
                attachment.bytes.inputStream().use { input -> file.outputStream().use { input.copyTo(it) } }
                val borrowed = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                borrowedDescriptor = borrowed.fileDescriptor
                try {
                    val real = PdfSessionFactory.open(borrowed)
                    session = real
                    val recorder = PageRecorder(real, readPages)
                    // No close here: only the Extractor's use{} may close the recorder,
                    // so a forgotten engine close is caught by assertSessionClosed().
                    return PdfTextExtractor({ recorder }).extractJoinedText(cancel = ::secondPageCheckpoint)
                } finally {
                    borrowed.close()
                    borrowedClosed = true
                }
            } finally {
                // Outside the borrowed PFD's use: the released descriptor lets the
                // temp file be unlinked here; the test asserts it no longer exists.
                file.delete()
            }
        }

        private fun secondPageCheckpoint() {
            if (checkpoints.incrementAndGet() == SECOND_PAGE_CHECKPOINT) {
                caller?.cancel()
                caller?.ensureActive()
            }
        }

        fun assertSessionClosed() {
            val real = checkNotNull(session)
            try {
                real.pageCount()
                fail("cancelled extraction must close the real session")
            } catch (failure: PdfFailure) {
                assertEquals(PdfFailureCode.CLOSED, failure.code)
            }
        }

        fun assertTempFilesReleased() {
            tempFiles.forEach { file -> assertTrue("temp file released: $file", !file.exists()) }
        }

        companion object {
            const val SECOND_PAGE_CHECKPOINT = 2
        }
    }

    /** Thin observer around the real session; still the factory-created Pdfium session underneath. */
    private class PageRecorder(private val delegate: PdfSession, private val pages: MutableList<Int>) : PdfSession by delegate {
        override fun text(page: Int): PdfPageText {
            pages += page
            return delegate.text(page)
        }

        override fun close() {
            delegate.close()
        }
    }
}
