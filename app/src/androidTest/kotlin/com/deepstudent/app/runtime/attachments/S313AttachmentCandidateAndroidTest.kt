package com.deepstudent.app.runtime.attachments

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.backend.attachment.AttachmentReferenceResolver
import com.deepstudent.features.chat.backend.attachment.BoundedAttachmentReader
import com.deepstudent.features.chat.backend.attachment.ChatAttachmentRead
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStreams
import com.deepstudent.services.resources.api.AttachmentVerification
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.backend.AttachmentService
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.OutputStream
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class S313AttachmentCandidateAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = Files.createTempDirectory(context.cacheDir.toPath(), "s313_").toFile()
    private val bytes = "固定附件 🙂\n".repeat(100_000).encodeToByteArray()

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun durableReferenceAndVerifiedBytesSurviveDatabaseReopenAndBudgetRejection(): Unit = runBlocking {
        val saved = save(bytes)
        database().use { database ->
            val service = attachments(database)
            val resolved = AttachmentReferenceResolver(service).resolveByResource(saved.resourceId.value)
            assertEquals(saved, resolved)

            val rejected = read(service, saved, saved.size - 1) as ChatAttachmentRead.Failed
            assertEquals(BoundedAttachmentReader.CODE_BUDGET, rejected.code)

            val loaded = read(service, saved, saved.size) as ChatAttachmentRead.Loaded
            assertEquals(saved, loaded.metadata)
            assertArrayEquals(bytes, loaded.bytes)
            assertEquals(AttachmentVerification.VALID, service.verify(saved.id))
        }
    }

    @Test
    fun cancellingARealBlobReadKeepsTheSourceAndDurableReference(): Unit = runBlocking {
        val saved = save(bytes)
        database().use { database ->
            val service = attachments(database)
            val duringRead = CancelOnFirstChunk(service)
            val reading = async { read(duringRead, saved, saved.size) }
            val failure = runCatching { reading.await() }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertTrue(duringRead.cancelledAfterBytes)

            assertEquals(saved, AttachmentReferenceResolver(service).resolveByResource(saved.resourceId.value))
            assertEquals(AttachmentVerification.VALID, service.verify(saved.id))
            assertArrayEquals(bytes, (read(service, saved, saved.size) as ChatAttachmentRead.Loaded).bytes)
        }
    }

    @Test
    fun invalidImageBytesDoNotDestroyAnOtherwiseValidResource(): Unit = runBlocking {
        val payload = "not an image".encodeToByteArray()
        val saved = save(payload, "image/png")
        database().use { database ->
            val service = attachments(database)
            val rejected = read(service, saved, saved.size) as ChatAttachmentRead.Failed
            assertEquals(BoundedAttachmentReader.CODE_SNIFF, rejected.code)
            assertEquals(saved, AttachmentReferenceResolver(service).resolveByResource(saved.resourceId.value))
            assertArrayEquals(payload, checkNotNull(service.get(saved.id)).bytes)
        }
    }

    private suspend fun save(content: ByteArray, mediaType: String = "text/plain"): AttachmentMetadata = database().use { database ->
        content.inputStream().use {
            attachments(database).createStream(StreamAttachmentRequest("fixture", mediaType, content.size.toLong()), it)
        }
    }

    private suspend fun read(streams: AttachmentStreams, saved: AttachmentMetadata, limit: Long): ChatAttachmentRead =
        BoundedAttachmentReader.overStreams(streams).readBounded(saved.id, limit) {}

    private fun database() = DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, BundledMigrationSource(context))

    private fun attachments(database: SqlDatabase) =
        AttachmentService(SqlAttachmentRepository(database, root.resolve("vfs_blobs"), SystemWallClock))

    private class CancelOnFirstChunk(private val source: AttachmentStreams) : AttachmentStreams by source {
        var cancelledAfterBytes = false
            private set

        override suspend fun copyTo(
            id: String,
            output: OutputStream,
            includeDeleted: Boolean,
            onProgress: (Long) -> Unit,
        ): AttachmentMetadata? {
            val caller = currentCoroutineContext()
            return source.copyTo(id, output, includeDeleted) { bytes ->
                if (bytes > 0) {
                    cancelledAfterBytes = true
                    caller.cancel()
                }
                onProgress(bytes)
            }
        }
    }
}
