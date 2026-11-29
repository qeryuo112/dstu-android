package com.deepstudent.app.runtime.attachments

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.backend.attachment.AttachmentReferenceResolver
import com.deepstudent.features.chat.backend.attachment.BoundedAttachmentReader
import com.deepstudent.features.chat.backend.attachment.ChatAttachmentRef
import com.deepstudent.features.chat.backend.attachment.DeepSeekDocumentUploader
import com.deepstudent.features.chat.backend.attachment.DeepSeekFilesGate
import com.deepstudent.features.chat.backend.attachment.DeepSeekFilesTransport
import com.deepstudent.features.chat.backend.attachment.DeepSeekFilesTransportException
import com.deepstudent.features.chat.backend.attachment.DeepSeekUploadTarget
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.network.HttpLimits
import com.deepstudent.platform.network.NetworkHeader
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentVerification
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.backend.AttachmentService
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * S3.13 supplement: the real cache SQLite VFS is saved, closed, reopened and
 * then read through [BoundedAttachmentReader] into [DeepSeekDocumentUploader]
 * and a real device-local [MockWebServer] via [OkHttpNetworkTransport]. The
 * peer is bound explicitly to 127.0.0.1; the candidate's endpoint argument
 * must be the frozen official constant while the actual request always goes
 * to the loopback peer, and the whole multipart body is parsed and compared
 * byte-for-byte. No JVM-only replay peer is used.
 */
@RunWith(AndroidJUnit4::class)
class S313UploadLoopbackDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val root = Files.createTempDirectory(context.cacheDir.toPath(), "s313upload_").toFile()
    private val bytes = fixtureBytes("hello_world.pdf")
    private val fileName = "lesson.pdf"

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun uploadPostsTheWholeMultipartToTheLoopbackPeerAndKeepsTheSource(): Unit = runBlocking {
        val saved = saveAndClose()
        MockWebServer().use { server ->
            withLoopback(server)
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"file-api-loopback"}"""))
            OkHttpNetworkTransport().use { network ->
                database().use { database ->
                    val service = attachments(database)
                    val uploader = DeepSeekDocumentUploader(
                        BoundedAttachmentReader.overStreams(service),
                        loopbackTransport(network, server),
                    )
                    val result = uploader.uploadAll(plan(ref(saved)))
                        as DeepSeekDocumentUploader.UploadBatch.Completed
                    assertEquals(mapOf(saved.id to "file-api-loopback"), result.providerFileIds)
                    val recorded = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) {
                        "upload never reached the loopback peer"
                    }
                    assertRequestedLoopback(recorded, server)
                    assertMultipart(recorded, bytes, fileName)
                    assertEquals(1, server.requestCount)
                    assertSourceUnchanged(service, saved, bytes)
                }
            }
        }
    }

    @Test
    fun loopbackRejectionKeepsTheSourceAndDurableReference(): Unit = runBlocking {
        val saved = saveAndClose()
        MockWebServer().use { server ->
            withLoopback(server)
            server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"loopback rejected"}"""))
            OkHttpNetworkTransport().use { network ->
                database().use { database ->
                    val service = attachments(database)
                    val uploader = DeepSeekDocumentUploader(
                        BoundedAttachmentReader.overStreams(service),
                        loopbackTransport(network, server),
                    )
                    val result = uploader.uploadAll(plan(ref(saved)))
                    assertEquals(
                        DeepSeekFilesGate.CODE_UPLOAD_FAILED,
                        (result as DeepSeekDocumentUploader.UploadBatch.Failed).code,
                    )
                    assertRequestedLoopback(checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)), server)
                    assertEquals(1, server.requestCount)
                    assertSourceUnchanged(service, saved, bytes)
                }
            }
        }
    }

    @Test
    fun changedDraftBindingFailsBeforeAnyUploadAndKeepsTheSource(): Unit = runBlocking {
        val saved = saveAndClose()
        MockWebServer().use { server ->
            withLoopback(server)
            OkHttpNetworkTransport().use { network ->
                database().use { database ->
                    val service = attachments(database)
                    val broken = ChatAttachmentRef(saved.id, "0".repeat(64), saved.name)
                    val uploader = DeepSeekDocumentUploader(
                        BoundedAttachmentReader.overStreams(service),
                        loopbackTransport(network, server),
                    )
                    val result = uploader.uploadAll(plan(broken))
                    assertEquals(
                        BoundedAttachmentReader.CODE_HASH,
                        (result as DeepSeekDocumentUploader.UploadBatch.Failed).code,
                    )
                    assertEquals("changed binding must not upload", null, server.takeRequest(2, TimeUnit.SECONDS))
                    assertEquals(0, server.requestCount)
                    assertSourceUnchanged(service, saved, bytes)
                }
            }
        }
    }

    @Test
    fun cancellingAfterTheRequestIsTakenPublishesNoReceipt(): Unit = runBlocking {
        val saved = saveAndClose()
        MockWebServer().use { server ->
            withLoopback(server)
            // SocketPolicy.NO_RESPONSE: the peer holds the request open with no reply.
            // We only claim "no receipt + no rollback promise", not a remote rollback.
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            OkHttpNetworkTransport().use { network ->
                database().use { database ->
                    val service = attachments(database)
                    val receipt = CompletableDeferred<DeepSeekDocumentUploader.UploadBatch>()
                    val job = launch(Dispatchers.IO) {
                        receipt.complete(
                            DeepSeekDocumentUploader(
                                BoundedAttachmentReader.overStreams(service),
                                loopbackTransport(network, server),
                            ).uploadAll(plan(ref(saved))),
                        )
                    }
                    // The complete multipart was already received before the suspended
                    // transport is cancelled; then the real child job is cancelled.
                    val recorded = checkNotNull(server.takeRequest(15, TimeUnit.SECONDS)) {
                        "upload request never reached the peer"
                    }
                    assertRequestedLoopback(recorded, server)
                    assertMultipart(recorded, bytes, fileName)
                    job.cancelAndJoin()
                    assertTrue("real child job is cancelled", job.isCancelled)
                    assertTrue("normal completion published no receipt", !receipt.isCompleted)
                    assertEquals(1, server.requestCount)
                    assertSourceUnchanged(service, saved, bytes)
                }
            }
        }
    }

    /** Binds the fixture peer to loopback explicitly and returns its /files endpoint. */
    private fun withLoopback(server: MockWebServer) {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    private fun loopbackEndpoint(server: MockWebServer) = "http://127.0.0.1:${server.port}/files"

    private fun assertRequestedLoopback(recorded: RecordedRequest, server: MockWebServer) {
        assertEquals("POST", recorded.method)
        assertEquals("/files", recorded.path)
        assertEquals("127.0.0.1:${server.port}", recorded.getHeader("Host"))
    }

    private suspend fun saveAndClose(): AttachmentMetadata = database().use { database ->
        attachments(database).createStream(
            StreamAttachmentRequest(fileName, "application/pdf", bytes.size.toLong()),
            bytes.inputStream(),
        )
    }

    private fun ref(saved: AttachmentMetadata) = ChatAttachmentRef(saved.id, saved.sha256, saved.name)

    private fun plan(ref: ChatAttachmentRef) = DeepSeekDocumentUploader.Plan(
        DeepSeekUploadTarget(
            "https://api.deepseek.com",
            "deepseek-flash",
            ProviderProtocol.OPENAI_RESPONSES,
            "cfg-loopback",
            filesEnabled = true,
        ),
        listOf(ref),
        expiresAfterSeconds = 600,
    )

    /**
     * The candidate hands over the frozen official endpoint; the actual request
     * always targets the device-local peer URL. Anything else fails the test.
     */
    private fun loopbackTransport(network: OkHttpNetworkTransport, server: MockWebServer) = DeepSeekFilesTransport { _, endpoint, body ->
        assertEquals(DeepSeekDocumentUploader.OFFICIAL_FILES_ENDPOINT, endpoint)
        val request = NetworkRequest(
            loopbackEndpoint(server),
            "POST",
            listOf(NetworkHeader("Content-Type", body.contentType)),
            body.bytes,
        )
        val response = network.execute(request, HttpLimits(maxResponseBytes = 4_096))
        if (response.head.statusCode != 200) {
            throw DeepSeekFilesTransportException(
                DeepSeekFilesGate.CODE_UPLOAD_FAILED,
                "loopback peer rejected ${response.head.statusCode}",
            )
        }
        (JsonValue.parseObject(response.body.decodeToString())["id"] as JsonValue.Text).value
    }

    private suspend fun assertSourceUnchanged(service: AttachmentService, saved: AttachmentMetadata, original: ByteArray) {
        val content = checkNotNull(service.get(saved.id))
        assertEquals(saved, content.metadata)
        assertArrayEquals(original, content.bytes)
        assertEquals(AttachmentVerification.VALID, service.verify(saved.id))
        assertEquals(saved, AttachmentReferenceResolver(service).resolveByResource(saved.resourceId.value))
    }

    /** Parses the complete multipart body: exact framing, field values and file bytes. */
    private fun assertMultipart(recorded: RecordedRequest, fileBytes: ByteArray, name: String) {
        val contentType = checkNotNull(recorded.getHeader("Content-Type")) { "missing content type" }
        assertTrue(contentType, contentType.startsWith("multipart/form-data; boundary="))
        val boundary = contentType.substringAfter("boundary=")
        val body = recorded.body.readByteArray()
        assertTrue("opening boundary", body.beginsWith("--$boundary\r\n".toByteArray()))
        assertTrue("closing boundary", body.endsWithBytes("--$boundary--\r\n".toByteArray()))
        val parts = multipartParts(body, boundary)
        assertEquals(4, parts.size)
        assertEquals("rich_layout_recognition", fieldValue(parts[0], "purpose"))
        assertEquals("created_at", fieldValue(parts[1], "expires_after[anchor]"))
        assertEquals("600", fieldValue(parts[2], "expires_after[seconds]"))
        val file = parts[3]
        assertTrue(
            file.headers,
            file.headers.contains("Content-Disposition: form-data; name=\"file\"; filename=\"$name\""),
        )
        assertTrue(file.headers, file.headers.contains("Content-Type: application/octet-stream"))
        assertArrayEquals(fileBytes, file.payload)
    }

    private fun fieldValue(part: MultipartPart, field: String): String {
        assertTrue(
            part.headers,
            part.headers.contains("Content-Disposition: form-data; name=\"$field\""),
        )
        return part.payload.decodeToString()
    }

    private class MultipartPart(val headers: String, val payload: ByteArray)

    private fun multipartParts(body: ByteArray, boundary: String): List<MultipartPart> {
        val delimiter = "--$boundary".toByteArray()
        val indices = mutableListOf<Int>()
        var cursor = 0
        while (true) {
            val found = indexOfBytes(body, delimiter, cursor) ?: break
            indices += found
            cursor = found + delimiter.size
        }
        assertTrue("expected at least one part", indices.size >= 2)
        return (0 until indices.size - 1).map { index ->
            var start = indices[index] + delimiter.size
            if (body.beginsWithAt("\r\n".toByteArray(), start)) start += 2
            var end = indices[index + 1]
            if (end - 2 >= start && body.copyOfRange(end - 2, end).contentEquals("\r\n".toByteArray())) end -= 2
            val headerEnd = checkNotNull(indexOfBytes(body, "\r\n\r\n".toByteArray(), start)) {
                "part without header terminator"
            }
            assertTrue("malformed part", headerEnd < end)
            MultipartPart(
                body.copyOfRange(start, headerEnd).decodeToString(),
                body.copyOfRange(headerEnd + 4, end),
            )
        }
    }

    private fun ByteArray.beginsWith(prefix: ByteArray): Boolean = beginsWithAt(prefix, 0)

    private fun ByteArray.beginsWithAt(prefix: ByteArray, offset: Int): Boolean =
        size - offset >= prefix.size && prefix.indices.all { this[offset + it] == prefix[it] }

    private fun ByteArray.endsWithBytes(suffix: ByteArray): Boolean =
        size >= suffix.size && suffix.indices.all { this[size - suffix.size + it] == suffix[it] }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int? {
        outer@ for (index in from..(haystack.size - needle.size)) {
            for (offset in needle.indices) {
                if (haystack[index + offset] != needle[offset]) continue@outer
            }
            return index
        }
        return null
    }

    private fun fixtureBytes(name: String): ByteArray = instrumentation.context.assets.open(name).use { it.readBytes() }

    private fun database() = DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, BundledMigrationSource(context))

    private fun attachments(database: SqlDatabase) =
        AttachmentService(SqlAttachmentRepository(database, root.resolve("vfs_blobs"), SystemWallClock))
}
