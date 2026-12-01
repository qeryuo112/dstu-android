package com.deepstudent.app.runtime.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.backend.application.tools.toolResultPreview
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStorage
import com.deepstudent.services.resources.api.AttachmentStreams
import com.deepstudent.services.resources.api.AttachmentTimes
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.backend.AttachmentService
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CancellationException

@RunWith(AndroidJUnit4::class)
class S318AttachmentArtifactsTest {
    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var root: File
    private val migrations by lazy { BundledMigrationSource(targetContext) }
    private val databaseFile get() = File(root, "vfs.db")
    private val blobs get() = File(root, "vfs_blobs")

    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", targetContext.packageName)
        root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "s318-artifacts").toFile()
    }

    @After fun cleanup() {
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test fun storesOriginalBytesAndPreviewStaysOnCodePointBoundary(): Unit = runBlocking {
        val content = buildString { repeat(400) { append("粤𠮷") } }
        val bytes = content.toByteArray(Charsets.UTF_8)
        assertTrue("fixture exceeds the preview window", bytes.size > 2048)

        val ref = store(bytes)
        assertEquals(bytes.size.toLong(), ref.bytes)
        assertEquals(Digests.sha256Hex(bytes), ref.sha256)
        assertTrue(ref.attachmentId.isNotEmpty())
        assertTrue(ref.resourceId.isNotEmpty())

        val reopened = ByteArrayOutputStream()
        open().use { db ->
            val service = AttachmentService(SqlAttachmentRepository(db, blobs, SystemWallClock))
            val metadata = checkNotNull(service.copyTo(ref.attachmentId, reopened))
            assertEquals(Digests.sha256Hex(bytes), metadata.sha256)
            assertEquals(bytes.size.toLong(), metadata.size)
        }
        assertArrayEquals(bytes, reopened.toByteArray())

        val preview = toolResultPreview(content, maxUtf8Bytes = 2048)
        val previewBytes = preview.toByteArray(Charsets.UTF_8).size
        assertTrue("preview keeps whole code points at the boundary", previewBytes in 2045..2048)
        assertTrue("preview is an exact prefix", content.startsWith(preview))
        assertTrue(preview.isNotEmpty())
    }

    @Test fun mismatchedMetadataIsRejectedWithoutAReference(): Unit = runBlocking {
        val bytes = "tool payload".toByteArray(Charsets.UTF_8)

        val wrongHash = RecordingStreams(metadata(bytes.size.toLong(), "0".repeat(64)))
        val hashFailure = runCatching { S318AttachmentArtifacts(wrongHash).store(bytes) }.exceptionOrNull()
        assertTrue("a non-matching hash must not yield a reference", hashFailure is IllegalStateException)
        assertEquals(1, wrongHash.creates)

        val wrongSize = RecordingStreams(metadata(bytes.size + 1L, Digests.sha256Hex(bytes)))
        val sizeFailure = runCatching { S318AttachmentArtifacts(wrongSize).store(bytes) }.exceptionOrNull()
        assertTrue("a non-matching size must not yield a reference", sizeFailure is IllegalStateException)
    }

    @Test fun oversizedArtifactNeverReachesTheResourcePort(): Unit = runBlocking {
        val streams = RecordingStreams(metadata(0, ""))
        val bytes = ByteArray(S318AttachmentArtifacts.MAX_ARTIFACT_BYTES + 1)

        val failure = runCatching { S318AttachmentArtifacts(streams).store(bytes) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("the resource port is not touched", 0, streams.creates)
    }

    @Test fun storeDoesNotSwallowCancellation(): Unit = runBlocking {
        val streams = object : AttachmentStreams {
            override suspend fun createStream(
                request: StreamAttachmentRequest,
                input: InputStream,
                onProgress: (Long) -> Unit,
            ): AttachmentMetadata = throw CancellationException("synthetic cancellation")

            override suspend fun copyTo(
                id: String,
                output: OutputStream,
                includeDeleted: Boolean,
                onProgress: (Long) -> Unit,
            ): AttachmentMetadata? = null
        }
        val outcome = runCatching {
            S318AttachmentArtifacts(streams).store("payload".toByteArray(Charsets.UTF_8))
        }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }

    private suspend fun store(bytes: ByteArray) = open().use { db ->
        val service = AttachmentService(SqlAttachmentRepository(db, blobs, SystemWallClock))
        S318AttachmentArtifacts(service).store(bytes)
    }

    private fun open() = DatabaseFactory.openShared(databaseFile, SharedDatabase.VFS, migrations)

    private fun metadata(size: Long, sha256: String) = AttachmentMetadata(
        id = "att_fixture",
        resourceId = ResourceId.parse("res_fixture"),
        name = "tool-result.json",
        mediaType = "application/json",
        storage = AttachmentStorage(size, sha256, blobHash = null),
        times = AttachmentTimes("2026-11-30T00:00:00.000Z", "2026-11-30T00:00:00.000Z", null),
    )

    private class RecordingStreams(private val result: AttachmentMetadata) : AttachmentStreams {
        var creates = 0

        override suspend fun createStream(
            request: StreamAttachmentRequest,
            input: InputStream,
            onProgress: (Long) -> Unit,
        ): AttachmentMetadata {
            creates++
            input.readBytes()
            return result
        }

        override suspend fun copyTo(
            id: String,
            output: OutputStream,
            includeDeleted: Boolean,
            onProgress: (Long) -> Unit,
        ): AttachmentMetadata? = null
    }
}
