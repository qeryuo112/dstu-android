package com.deepstudent.features.chat.backend.application.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolLoopArtifactTest {
    @Test fun previewReturnsShortTextUnchanged() {
        assertEquals("short text", toolResultPreview("short text", maxUtf8Bytes = 2048))
        assertEquals("", toolResultPreview("", maxUtf8Bytes = 2048))
        assertEquals("", toolResultPreview("anything", maxUtf8Bytes = 0))
    }

    @Test fun previewRefusesNegativeLimit() {
        assertThrows(IllegalArgumentException::class.java) { toolResultPreview("text", maxUtf8Bytes = -1) }
    }

    @Test fun previewNeverSplitsAMultiByteCodePoint() {
        val text = "a粤𠮷z"
        assertEquals("", toolResultPreview(text, maxUtf8Bytes = 0))
        assertEquals("a", toolResultPreview(text, maxUtf8Bytes = 1))
        assertEquals("a", toolResultPreview(text, maxUtf8Bytes = 2))
        assertEquals("a", toolResultPreview(text, maxUtf8Bytes = 3))
        assertEquals("a粤", toolResultPreview(text, maxUtf8Bytes = 4))
        assertEquals("a粤", toolResultPreview(text, maxUtf8Bytes = 7))
        assertEquals("a粤𠮷", toolResultPreview(text, maxUtf8Bytes = 8))
        assertEquals(text, toolResultPreview(text, maxUtf8Bytes = 16))
    }

    @Test fun previewKeepsASurrogatePairWhole() {
        assertEquals("", toolResultPreview("𠮷z", maxUtf8Bytes = 3))
        assertEquals("𠮷", toolResultPreview("𠮷z", maxUtf8Bytes = 4))
        assertEquals("𠮷z", toolResultPreview("𠮷z", maxUtf8Bytes = 5))
    }

    @Test fun previewUsesTheLongestPrefixThatFitsTheByteBoundary() {
        val text = "粤".repeat(1000)
        val preview = toolResultPreview(text, maxUtf8Bytes = 2048)
        val bytes = preview.toByteArray(Charsets.UTF_8).size
        assertEquals(2046, bytes)
        assertEquals(682, preview.length)
        assertTrue(bytes in 2045..2048)
        assertTrue(text.startsWith(preview))
    }
}
