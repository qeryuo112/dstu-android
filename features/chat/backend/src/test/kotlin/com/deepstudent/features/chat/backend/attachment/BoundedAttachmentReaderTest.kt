package com.deepstudent.features.chat.backend.attachment

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class BoundedAttachmentReaderTest {
    private fun png(): ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3,
    )

    private fun metadata(
        id: String,
        size: Int,
        sha256: String,
        mediaType: String = "image/png",
    ): com.deepstudent.services.resources.api.AttachmentMetadata = com.deepstudent.services.resources.api.AttachmentMetadata(
        id = id,
        resourceId = com.deepstudent.core.common.id.ResourceId.parse("res-1"),
        name = "$id.png",
        mediaType = mediaType,
        storage = com.deepstudent.services.resources.api.AttachmentStorage(
            size = size.toLong(),
            sha256 = sha256,
            blobHash = null,
        ),
        times = com.deepstudent.services.resources.api.AttachmentTimes(
            createdAt = "t",
            updatedAt = "t",
            deletedAt = null,
        ),
    )

    @Test
    fun `bounded read loads verified png`() = runBlocking {
        val bytes = png()
        val sha = com.deepstudent.core.common.id.Digests.sha256Hex(bytes)
        val reader = BoundedAttachmentReader { id, _, sink ->
            sink.write(bytes)
            metadata(id, bytes.size, sha)
        }
        val read = reader.readBounded("att-1", maxBytes = 1024, cancel = {})
        assertTrue(read is ChatAttachmentRead.Loaded)
        val loaded = read as ChatAttachmentRead.Loaded
        assertEquals(sha, loaded.sha256)
        assertEquals(SniffedMediaFormat.PNG, loaded.sniffed)
        assertTrue(loaded.declaredIsImage)
        assertTrue(loaded.bytes.contentEquals(bytes))
    }

    @Test
    fun `over-budget read fails before buffering whole blob`() = runBlocking {
        val big = ByteArray(2048) { 0x25 }
        val sha = com.deepstudent.core.common.id.Digests.sha256Hex(big)
        var wrote = 0
        val reader = BoundedAttachmentReader { id, _, sink ->
            while (wrote < big.size) {
                sink.write(big, wrote, 512)
                wrote += 512
            }
            metadata(id, big.size, sha)
        }
        val read = reader.readBounded("att-1", maxBytes = 1024, cancel = {})
        assertTrue(read is ChatAttachmentRead.Failed)
        assertEquals(BoundedAttachmentReader.CODE_BUDGET, (read as ChatAttachmentRead.Failed).code)
        assertFalse(read.message.contains("2048"))
    }

    @Test
    fun `hash mismatch fails`() = runBlocking {
        val bytes = png()
        val reader = BoundedAttachmentReader { id, _, sink ->
            sink.write(bytes)
            metadata(id, bytes.size, "0".repeat(64))
        }
        val read = reader.readBounded("att-1", maxBytes = 1024, cancel = {})
        assertEquals(BoundedAttachmentReader.CODE_HASH, (read as ChatAttachmentRead.Failed).code)
    }

    @Test
    fun `size mismatch fails`() = runBlocking {
        val bytes = png()
        val sha = com.deepstudent.core.common.id.Digests.sha256Hex(bytes)
        val reader = BoundedAttachmentReader { id, _, sink ->
            sink.write(bytes)
            metadata(id, bytes.size + 1, sha)
        }
        val read = reader.readBounded("att-1", maxBytes = 1024, cancel = {})
        assertEquals(BoundedAttachmentReader.CODE_SIZE, (read as ChatAttachmentRead.Failed).code)
    }

    @Test
    fun `image declared but non-image bytes are dropped`() = runBlocking {
        val bytes = "definitely not an image".toByteArray()
        val sha = com.deepstudent.core.common.id.Digests.sha256Hex(bytes)
        val reader = BoundedAttachmentReader { id, _, sink ->
            sink.write(bytes)
            metadata(id, bytes.size, sha, mediaType = "image/png")
        }
        val read = reader.readBounded("att-1", maxBytes = 1024, cancel = {})
        assertEquals(BoundedAttachmentReader.CODE_SNIFF, (read as ChatAttachmentRead.Failed).code)
    }

    @Test
    fun `non-image declaration keeps sniffed audio`() = runBlocking {
        val bytes = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WAVE".toByteArray() + ByteArray(8)
        val sha = com.deepstudent.core.common.id.Digests.sha256Hex(bytes)
        val reader = BoundedAttachmentReader { id, _, sink ->
            sink.write(bytes)
            metadata(id, bytes.size, sha, mediaType = "audio/wav")
        }
        val read = reader.readBounded("att-1", maxBytes = 1024, cancel = {})
        assertTrue(read is ChatAttachmentRead.Loaded)
        assertEquals(SniffedMediaFormat.WAV, (read as ChatAttachmentRead.Loaded).sniffed)
    }

    @Test
    fun `missing attachment fails`() = runBlocking {
        val reader = BoundedAttachmentReader { _, _, _ -> null }
        val read = reader.readBounded("att-1", maxBytes = 1024, cancel = {})
        assertEquals(BoundedAttachmentReader.CODE_NOT_FOUND, (read as ChatAttachmentRead.Failed).code)
    }

    @Test
    fun `zero or negative budget fails immediately`() = runBlocking {
        var called = false
        val reader = BoundedAttachmentReader { _, _, _ ->
            called = true
            null
        }
        val read = reader.readBounded("att-1", maxBytes = -1)
        assertEquals(BoundedAttachmentReader.CODE_BUDGET, (read as ChatAttachmentRead.Failed).code)
        assertFalse(called)
    }

    @Test
    fun `cancellation propagates as CancellationException instead of Failed`() {
        try {
            runBlocking {
                val reader = BoundedAttachmentReader { _, _, _ -> metadata("att-1", 0, "0".repeat(64)) }
                reader.readBounded("att-1", maxBytes = 1024, cancel = { throw CancellationException("stop") })
            }
            org.junit.Assert.fail("expected ensureActive to propagate cancellation")
        } catch (expected: CancellationException) {
            assertEquals("stop", expected.message)
        }
    }

    @Test
    fun `strict utf8 decode rejects repaired bytes`() {
        val valid = "你好".toByteArray(Charsets.UTF_8)
        assertEquals("你好", StrictUtf8.decode(valid))
        val lone = byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte())
        assertNull(StrictUtf8.decode(lone))
        assertFalse(StrictUtf8.check(lone))
    }

    @Test
    fun `size capped buffer trips at the cap`() {
        val buffer = ByteArrayOutputStream()
        val sink = BoundedAttachmentReader.SizeCappedBuffer(buffer, 4)
        sink.write(byteArrayOf(1, 2), 0, 2)
        try {
            sink.write(byteArrayOf(3, 4, 5), 0, 3)
            org.junit.Assert.fail("expected overflow")
        } catch (_: Exception) {
            // Overflow is intentionally an internal signal; size stays under cap.
        }
        assertEquals(2, buffer.size())
    }
}
