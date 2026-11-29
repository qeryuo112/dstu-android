package com.deepstudent.features.chat.backend.attachment

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStorage
import com.deepstudent.services.resources.api.AttachmentTimes
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrepareChatAttachmentsTest {
    private val files = listOf(
        FileFixture("notes", "text/plain", "笔记🙂".encodeToByteArray()),
        FileFixture("picture", "image/png", byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)),
        FileFixture("document", "application/pdf", "%PDF-1.4\n".encodeToByteArray()),
        FileFixture("recording", "audio/wav", "RIFF".encodeToByteArray() + ByteArray(4) + "WAVE".encodeToByteArray()),
    )
    private val reader = BoundedAttachmentReader { id, _, sink ->
        files.find { it.id == id }?.also { sink.write(it.bytes) }?.metadata
    }
    private val prepare = PrepareChatAttachments(reader, pdf = { "page one\n\npage two" })

    @Test
    fun verifiedInputsKeepTheirDraftOrder() = runTest {
        val ready = prepare.prepare(refs(), ModelCapabilities(images = true, audio = true), 1024) as AttachmentPreparation.Ready
        assertEquals(PreparedAttachmentPart.Text("笔记🙂"), ready.parts[0])
        assertEquals("image/png", (ready.parts[1] as PreparedAttachmentPart.Media).part.mediaType)
        assertEquals(PreparedAttachmentPart.Text("page one\n\npage two"), ready.parts[2])
        assertEquals("audio/wav", (ready.parts[3] as PreparedAttachmentPart.Media).part.mediaType)
    }

    @Test
    fun capabilityBudgetAndReferenceFailuresPublishNoPartialParts() = runTest {
        val before = refs()
        val unsupported = prepare.prepare(before, ModelCapabilities(), 1024)
        assertEquals(AttachmentPreparation.Rejected(1, "ATTACHMENT_INPUT_UNAVAILABLE"), unsupported)
        val budget = prepare.prepare(before, ModelCapabilities(images = true), files.first().bytes.size.toLong())
        assertEquals(AttachmentPreparation.Rejected(1, BoundedAttachmentReader.CODE_BUDGET), budget)
        val mismatched = before.first().copy(sha256 = "0".repeat(64))
        val changed = prepare.prepare(listOf(mismatched), ModelCapabilities(), 1024)
        assertEquals(AttachmentPreparation.Rejected(0, "ATTACHMENT_REFERENCE_CHANGED"), changed)
        assertTrue(prepare.prepare(before, ModelCapabilities(images = true, audio = true), 1024) is AttachmentPreparation.Ready)
        assertEquals(before, refs())
    }

    private fun refs() = files.map { it.metadata.draftReference() }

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
