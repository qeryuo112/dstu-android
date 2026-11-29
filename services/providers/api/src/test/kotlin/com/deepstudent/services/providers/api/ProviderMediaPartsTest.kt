package com.deepstudent.services.providers.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderMediaPartsTest {
    private fun pngBytes(): ByteArray = byteArrayOf(
        0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3,
    )

    @Test
    fun `sniff detects the frozen image prefixes`() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte())
        val png = pngBytes()
        val gif87 = byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x37, 0x61)
        val gif89 = byteArrayOf(0x47, 0x49, 0x46, 0x38, 0x39, 0x61)
        val webp = "RIFF".toByteArray() + ByteArray(4) + "WEBP".toByteArray()
        val bmp = byteArrayOf(0x42, 0x4d, 0, 0)
        assertEquals(SniffedMediaFormat.JPEG, SniffedMediaFormat.sniff(jpeg))
        assertEquals(SniffedMediaFormat.PNG, SniffedMediaFormat.sniff(png))
        assertEquals(SniffedMediaFormat.GIF, SniffedMediaFormat.sniff(gif87))
        assertEquals(SniffedMediaFormat.GIF, SniffedMediaFormat.sniff(gif89))
        assertEquals(SniffedMediaFormat.WEBP, SniffedMediaFormat.sniff(webp))
        assertEquals(SniffedMediaFormat.BMP, SniffedMediaFormat.sniff(bmp))
        assertNull(SniffedMediaFormat.sniff(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `part validates base64 against bytes and redacts toString`() {
        val bytes = pngBytes()
        val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val part = ProviderMediaPart(
            sniffed = SniffedMediaFormat.PNG,
            bytes = bytes,
            base64 = base64,
            durableId = "att-1",
            sha256 = com.deepstudent.core.common.id.Digests.sha256Hex(bytes),
            size = bytes.size.toLong(),
        )
        assertEquals("image/png", part.mediaType)
        assertEquals(ProviderMediaKind.IMAGE, part.kind)
        assertEquals(
            "ProviderMediaPart(mediaType=image/png, durableId=att-1, sha256=${part.sha256.take(12)}, size=${bytes.size})",
            part.toString(),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `part rejects base64 that does not match bytes`() {
        val bytes = pngBytes()
        ProviderMediaPart(
            sniffed = SniffedMediaFormat.PNG,
            bytes = bytes,
            base64 = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2)),
            durableId = "att-1",
            sha256 = com.deepstudent.core.common.id.Digests.sha256Hex(bytes),
            size = bytes.size.toLong(),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `part rejects size mismatch`() {
        val bytes = pngBytes()
        ProviderMediaPart(
            sniffed = SniffedMediaFormat.PNG,
            bytes = bytes,
            base64 = java.util.Base64.getEncoder().encodeToString(bytes),
            durableId = "att-1",
            sha256 = com.deepstudent.core.common.id.Digests.sha256Hex(bytes),
            size = bytes.size + 1L,
        )
    }

    @Test
    fun `kind mapping follows frozen infer_file_type`() {
        assertEquals(ProviderMediaKind.IMAGE, ProviderMediaKind.of("image/png"))
        assertEquals(ProviderMediaKind.AUDIO, ProviderMediaKind.of("AUDIO/wav"))
        assertEquals(ProviderMediaKind.VIDEO, ProviderMediaKind.of("video/mp4"))
        assertEquals(ProviderMediaKind.DOCUMENT, ProviderMediaKind.of("application/pdf"))
        assertEquals(ProviderMediaKind.DOCUMENT, ProviderMediaKind.of("text/plain"))
    }

    @Test
    fun `turn keeps order and caps at the frozen twenty`() {
        val bytes = pngBytes()
        val base64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val sha = com.deepstudent.core.common.id.Digests.sha256Hex(bytes)
        fun part(index: Int) = ProviderMediaPart(
            sniffed = SniffedMediaFormat.PNG,
            bytes = bytes,
            base64 = base64,
            durableId = "att-$index",
            sha256 = sha,
            size = bytes.size.toLong(),
        )
        val turn = ProviderMediaTurn(listOf(part(2), part(1)))
        assertEquals(listOf("att-2", "att-1"), turn.parts.map { it.durableId })
        try {
            ProviderMediaTurn((1..21).map(::part))
            org.junit.Assert.fail("expected cap")
        } catch (expected: IllegalArgumentException) {
            assertEquals("too many media parts in one turn", expected.message)
        }
    }

    @Test
    fun `unsupported codes round-trip from wire`() {
        assertEquals(
            ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED,
            ProviderMediaUnsupportedCode.fromWire("media_kind_unsupported"),
        )
        assertNull(ProviderMediaUnsupportedCode.fromWire("other"))
    }
}
