package com.deepstudent.services.providers.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ProviderMediaDecision
import com.deepstudent.services.providers.api.ProviderMediaPart
import com.deepstudent.services.providers.api.ProviderMediaUnsupportedCode
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.SniffedMediaFormat
import com.deepstudent.services.providers.data.ProviderMediaUnsupportedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

class ProviderMediaPartEncoderTest {
    private fun pngPart(durableId: String = "att-1"): ProviderMediaPart {
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3)
        return ProviderMediaPart(
            sniffed = SniffedMediaFormat.PNG,
            bytes = bytes,
            base64 = Base64.getEncoder().encodeToString(bytes),
            durableId = durableId,
            sha256 = Digests.sha256Hex(bytes),
            size = bytes.size.toLong(),
        )
    }

    private fun pdfPart(durableId: String = "att-doc"): ProviderMediaPart {
        val bytes = "%PDF-1.4 test".toByteArray()
        return ProviderMediaPart(
            sniffed = SniffedMediaFormat.PDF,
            bytes = bytes,
            base64 = Base64.getEncoder().encodeToString(bytes),
            durableId = durableId,
            sha256 = Digests.sha256Hex(bytes),
            size = bytes.size.toLong(),
        )
    }

    private fun wavPart(durableId: String = "att-wav"): ProviderMediaPart {
        val bytes = "RIFF".toByteArray() + ByteArray(4) + "WAVE".toByteArray() + ByteArray(4)
        return ProviderMediaPart(
            sniffed = SniffedMediaFormat.WAV,
            bytes = bytes,
            base64 = Base64.getEncoder().encodeToString(bytes),
            durableId = durableId,
            sha256 = Digests.sha256Hex(bytes),
            size = bytes.size.toLong(),
        )
    }

    private val imageCaps = ModelCapabilities(images = true)
    private val audioCaps = ModelCapabilities(images = true, audio = true)
    private val plainCaps = ModelCapabilities()

    private fun textOf(value: JsonValue, type: String): String {
        val obj = value as? JsonValue.Array ?: error("expected array part")
        return obj.values.mapNotNull { item ->
            ((item as? JsonValue.Object)?.get(type) as? JsonValue.Text)?.value
        }.joinToString()
    }

    @Test
    fun `responses user turn uses input_text then input_image`() {
        val part = pngPart()
        val content = ProviderMediaPartEncoder.encodeUserContent(
            ProviderProtocol.OPENAI_RESPONSES,
            "describe this",
            listOf(part),
            imageCaps,
        )!!
        val items = (content as JsonValue.Array).values
        assertEquals(2, items.size)
        assertEquals(
            JsonValue.obj("type" to JsonValue.text("input_text"), "text" to JsonValue.text("describe this")),
            items[0],
        )
        assertEquals(
            JsonValue.obj(
                "type" to JsonValue.text("input_image"),
                "image_url" to JsonValue.text("data:image/png;base64,${part.base64}"),
            ),
            items[1],
        )
    }

    @Test
    fun `responses documents require an uploaded file id and ride input_file`() {
        val part = pdfPart()
        try {
            ProviderMediaPartEncoder.encodeUserContent(
                ProviderProtocol.OPENAI_RESPONSES,
                "summarize",
                listOf(part),
                plainCaps,
            )
            fail("expected missing file id failure")
        } catch (expected: ProviderMediaUnsupportedException) {
            assertEquals(ProviderMediaUnsupportedCode.PROTOCOL_MEDIA_UNSUPPORTED, expected.code)
        }
        val content = ProviderMediaPartEncoder.encodeUserContent(
            ProviderProtocol.OPENAI_RESPONSES,
            "summarize",
            listOf(part),
            plainCaps,
            uploadedFileIds = mapOf("att-doc" to "file-api-abc"),
        )!!
        val items = (content as JsonValue.Array).values
        assertEquals(
            JsonValue.obj("type" to JsonValue.text("input_file"), "file_id" to JsonValue.text("file-api-abc")),
            items[1],
        )
    }

    @Test
    fun `responses rejects audio as a fixed failure`() {
        try {
            ProviderMediaPartEncoder.encodeUserContent(
                ProviderProtocol.OPENAI_RESPONSES,
                "",
                listOf(wavPart()),
                audioCaps,
            )
            fail("expected responses audio failure")
        } catch (expected: ProviderMediaUnsupportedException) {
            assertEquals(ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED, expected.code)
        }
    }

    @Test
    fun `chat completions audio rides input_audio with wav format`() {
        val part = wavPart()
        val content = ProviderMediaPartEncoder.encodeUserContent(
            ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
            "transcribe",
            listOf(part),
            audioCaps,
        )!!
        val items = (content as JsonValue.Array).values
        assertEquals(
            JsonValue.obj(
                "type" to JsonValue.text("input_audio"),
                "input_audio" to JsonValue.obj(
                    "data" to JsonValue.text(part.base64),
                    "format" to JsonValue.text("wav"),
                ),
            ),
            items[1],
        )
    }

    @Test
    fun `chat completions rejects unsupported audio formats and documents`() {
        val odd = pdfPart()
        try {
            ProviderMediaPartEncoder.encodeUserContent(
                ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
                "",
                listOf(odd),
                audioCaps,
            )
            fail("expected chat document failure")
        } catch (expected: ProviderMediaUnsupportedException) {
            assertEquals(ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED, expected.code)
        }
    }

    @Test
    fun `capability gate denies images without the model flag`() {
        val decision = ProviderMediaPartEncoder.decisionFor(
            ProviderProtocol.OPENAI_CHAT_COMPLETIONS,
            pngPart(),
            plainCaps,
        )
        assertTrue(decision is ProviderMediaDecision.Unsupported)
        assertEquals(
            ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED,
            (decision as ProviderMediaDecision.Unsupported).code,
        )
    }

    @Test
    fun `anthropic images become base64 blocks and audio fails fixed`() {
        val part = pngPart()
        val content = ProviderMediaPartEncoder.encodeUserContent(
            ProviderProtocol.ANTHROPIC_MESSAGES,
            "hi",
            listOf(part),
            imageCaps,
        )!!
        assertEquals(
            JsonValue.obj(
                "type" to JsonValue.text("image"),
                "source" to JsonValue.obj(
                    "type" to JsonValue.text("base64"),
                    "media_type" to JsonValue.text("image/png"),
                    "data" to JsonValue.text(part.base64),
                ),
            ),
            (content as JsonValue.Array).values[1],
        )
        try {
            ProviderMediaPartEncoder.encodeUserContent(
                ProviderProtocol.ANTHROPIC_MESSAGES,
                "",
                listOf(wavPart()),
                audioCaps,
            )
            fail("expected anthropic audio failure")
        } catch (expected: ProviderMediaUnsupportedException) {
            assertEquals(ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED, expected.code)
        }
    }

    @Test
    fun `gemini inlineData carries images and audio with text-only part`() {
        val image = pngPart("att-img")
        val wav = wavPart("att-wav")
        val content = ProviderMediaPartEncoder.encodeUserContent(
            ProviderProtocol.GOOGLE_GENERATE_CONTENT,
            "what is this",
            listOf(image, wav),
            audioCaps,
        )!!
        val items = (content as JsonValue.Array).values
        assertEquals(3, items.size)
        assertEquals(JsonValue.obj("text" to JsonValue.text("what is this")), items[0])
        assertEquals(
            JsonValue.obj(
                "inlineData" to JsonValue.obj(
                    "mimeType" to JsonValue.text("image/png"),
                    "data" to JsonValue.text(image.base64),
                ),
            ),
            items[1],
        )
        assertEquals(
            JsonValue.obj(
                "inlineData" to JsonValue.obj(
                    "mimeType" to JsonValue.text("audio/wav"),
                    "data" to JsonValue.text(wav.base64),
                ),
            ),
            items[2],
        )
    }

    @Test
    fun `gemini rejects documents instead of smuggling text`() {
        try {
            ProviderMediaPartEncoder.encodeUserContent(
                ProviderProtocol.GOOGLE_GENERATE_CONTENT,
                "",
                listOf(pdfPart()),
                plainCaps,
            )
            fail("expected gemini document failure")
        } catch (expected: ProviderMediaUnsupportedException) {
            assertEquals(ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED, expected.code)
        }
    }

    @Test
    fun `no media keeps the plain string path`() {
        assertNull(
            ProviderMediaPartEncoder.encodeUserContent(
                ProviderProtocol.OPENAI_RESPONSES,
                "plain",
                emptyList(),
                plainCaps,
            ),
        )
    }

    @Test
    fun `parts stay in request order across protocols`() {
        val first = pngPart("att-first")
        val second = pngPart("att-second")
        val content = ProviderMediaPartEncoder.encodeUserContent(
            ProviderProtocol.GOOGLE_GENERATE_CONTENT,
            "",
            listOf(first, second),
            imageCaps,
        )!!
        val items = (content as JsonValue.Array).values
        assertEquals(
            listOf(first.base64, second.base64),
            items.mapNotNull { item ->
                ((item as? JsonValue.Object)?.get("inlineData") as? JsonValue.Object)?.get("data")
            }.mapNotNull { (it as? JsonValue.Text)?.value },
        )
    }
}
