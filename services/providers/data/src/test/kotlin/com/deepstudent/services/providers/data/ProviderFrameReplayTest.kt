package com.deepstudent.services.providers.data

import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderFrameReplayTest {
    @Test
    fun `missing or empty ids always pass and allocate nothing`() {
        val gate = ProviderFrameReplay()
        repeat(3) {
            assertTrue(gate.accept(null, "response.output_text.delta", "same bytes"))
            assertTrue(gate.accept("", "response.output_text.delta", "same bytes"))
            assertTrue(gate.accept("\u0000injected", "response.output_text.delta", "same bytes"))
        }
        assertEquals(0, gate.rememberedFrames)
        assertEquals(0L, gate.duplicateFrames)
        assertEquals(0, gate.trackingSlots)
    }

    @Test
    fun `table is allocated lazily on the first trusted id`() {
        val gate = ProviderFrameReplay()
        assertTrue(gate.accept(null, "message", "no ids yet"))
        assertEquals(0, gate.trackingSlots)
        assertTrue(gate.accept("evt-1", "message", "first id"))
        assertTrue(gate.trackingSlots > 0)
        assertEquals(1, gate.rememberedFrames)
    }

    @Test
    fun `exact repeat of one explicit id is rejected`() {
        val gate = ProviderFrameReplay()
        assertTrue(gate.accept("evt-1", "response.output_text.delta", "{\"delta\":\"hi\"}"))
        assertFalse(gate.accept("evt-1", "response.output_text.delta", "{\"delta\":\"hi\"}"))
        assertFalse(gate.accept("evt-1", "response.output_text.delta", "{\"delta\":\"hi\"}"))
        assertEquals(1, gate.rememberedFrames)
        assertEquals(2L, gate.duplicateFrames)
    }

    @Test
    fun `distinct ids with identical text are all delivered`() {
        val gate = ProviderFrameReplay()
        val payload = "{\"delta\":\"same\"}"
        assertTrue(gate.accept("evt-1", "response.output_text.delta", payload))
        assertTrue(gate.accept("evt-2", "response.output_text.delta", payload))
        assertTrue(gate.accept("evt-3", "response.output_text.delta", payload))
        assertEquals(3, gate.rememberedFrames)
        assertEquals(0L, gate.duplicateFrames)
    }

    @Test
    fun `same cursor with different payload is preserved`() {
        val gate = ProviderFrameReplay()
        val first = "{\"delta\":\"a\"}"
        assertTrue(gate.accept("evt-1", "response.output_text.delta", first))
        assertTrue(gate.accept("evt-1", "response.output_text.delta", "{\"delta\":\"b\"}"))
        // Only the exact earlier bytes are a duplicate; the reused cursor keeps new content.
        assertFalse(gate.accept("evt-1", "response.output_text.delta", first))
        assertTrue(gate.accept("evt-1", "response.output_text.delta", "{\"delta\":\"c\"}"))
        assertEquals(1L, gate.duplicateFrames)
        assertEquals(3, gate.rememberedFrames)
    }

    @Test
    fun `same id and payload under another event type is preserved`() {
        val gate = ProviderFrameReplay()
        val payload = "{\"delta\":\"text\"}"
        assertTrue(gate.accept("evt-1", "response.output_text.delta", payload))
        assertTrue(gate.accept("evt-1", "response.reasoning_text.delta", payload))
        assertEquals(2, gate.rememberedFrames)
    }

    @Test
    fun `field boundaries are unambiguous`() {
        val gate = ProviderFrameReplay()
        assertTrue(gate.accept("ab", "c", "d"))
        assertTrue(gate.accept("a", "bc", "d"))
        assertTrue(gate.accept("a", "b", "cd"))
        assertTrue(gate.accept("abc", "", "d"))
        assertEquals(4, gate.rememberedFrames)
    }

    @Test
    fun `multi event frame is judged as one frame before decoding`() {
        val gate = ProviderFrameReplay()
        val frame = "{\"delta\":\"one\"}\n{\"delta\":\"two\"}\n{\"delta\":\"three\"}"
        var decodedEvents = 0
        fun deliver(id: String?) {
            if (!gate.accept(id, "message", frame)) return
            decodedEvents += frame.split('\n').size
        }
        deliver("evt-1")
        assertEquals(3, decodedEvents)
        deliver("evt-1")
        assertEquals(3, decodedEvents)
        deliver(null)
        assertEquals(6, decodedEvents)
        assertEquals(1, gate.rememberedFrames)
    }

    @Test
    fun `out of order and unknown ids only react to exact repeats`() {
        val gate = ProviderFrameReplay()
        assertTrue(gate.accept("evt-3", "message", "third"))
        assertTrue(gate.accept("evt-1", "message", "first"))
        assertTrue(gate.accept("unknown-xyz", "message", "odd"))
        assertTrue(gate.accept("evt-2", "message", "second"))
        assertFalse(gate.accept("evt-1", "message", "first"))
        assertTrue(gate.accept("evt-4", "message", "first"))
        assertEquals(5, gate.rememberedFrames)
        assertEquals(1L, gate.duplicateFrames)
    }

    @Test
    fun `inherited last event id is not passed as the current frame id`() {
        val gate = ProviderFrameReplay()
        val payload = "{\"delta\":\"same\"}"
        assertTrue(gate.accept("evt-1", "message", payload))
        assertFalse(gate.accept("evt-1", "message", payload))
        assertTrue(gate.accept(null, "message", payload))
        assertTrue(gate.accept(null, "message", payload))
        assertEquals(1, gate.rememberedFrames)
    }

    @Test
    fun `capacity boundary fails instead of forgetting frames`() {
        val events = RecordingLogger()
        val gate = ProviderFrameReplay(capacity = 4, logger = events)
        repeat(4) { index -> assertTrue(gate.accept("evt-$index", "message", "payload-$index")) }
        assertEquals(4, gate.rememberedFrames)
        assertFalse(gate.accept("evt-3", "message", "payload-3"))
        val failure = assertThrows(ProviderFrameReplayCapacityException::class.java) {
            gate.accept("evt-4", "message", "payload-4")
        }
        assertEquals(4, failure.capacity)
        assertEquals("provider frame replay capacity exceeded", failure.message)
        assertEquals(4, gate.rememberedFrames)
        assertTrue(events.records.any { it.event == "providers.frame_replay.capacity_exceeded" })
    }

    @Test
    fun `duplicates remain rejected after capacity is exhausted`() {
        val gate = ProviderFrameReplay(capacity = 1)
        assertTrue(gate.accept("evt-1", "message", "body"))
        assertThrows(ProviderFrameReplayCapacityException::class.java) {
            gate.accept("evt-2", "message", "body")
        }
        assertFalse(gate.accept("evt-1", "message", "body"))
    }

    @Test
    fun `growth keeps every remembered frame`() {
        val gate = ProviderFrameReplay(capacity = 1024)
        for (index in 0 until 512) assertTrue(gate.accept("evt-$index", "message", "payload-$index"))
        for (index in 0 until 512) assertFalse(gate.accept("evt-$index", "message", "payload-$index"))
        assertEquals(512, gate.rememberedFrames)
        assertEquals(512L, gate.duplicateFrames)
    }

    @Test
    fun `capacity input is validated`() {
        assertThrows(IllegalArgumentException::class.java) { ProviderFrameReplay(capacity = 0) }
        assertThrows(IllegalArgumentException::class.java) { ProviderFrameReplay(capacity = -1) }
        assertThrows(IllegalArgumentException::class.java) {
            ProviderFrameReplay(capacity = ProviderFrameReplay.MAX_CAPACITY + 1)
        }
    }

    @Test
    fun `diagnostics and toString never retain identifiers or payloads`() {
        val events = RecordingLogger()
        val gate = ProviderFrameReplay(logger = events)
        val id = "sensitive-id-123"
        val payload = "{\"delta\":\"private text\"}"
        assertTrue(gate.accept(id, "response.output_text.delta", payload))
        assertFalse(gate.accept(id, "response.output_text.delta", payload))
        assertTrue(gate.toString().startsWith("ProviderFrameReplay(capacity="))
        assertFalse(gate.toString().contains(id))
        assertFalse(gate.toString().contains("private text"))
        assertTrue(events.records.isNotEmpty())
        for (record in events.records) {
            val leaked = record.fields.asMap().keys.filter { it !in LOG_KEYS }
            assertEquals(emptyList<String>(), leaked)
            assertFalse(record.fields.toString().contains(id))
            assertFalse(record.fields.toString().contains("private text"))
        }
    }

    private class RecordingLogger : Logger {
        val records = mutableListOf<LogRecord>()

        override fun log(record: LogRecord) {
            records += record
        }
    }

    private companion object {
        val LOG_KEYS = setOf("owner", "category", "duplicates", "remembered", "capacity", "slots")
    }
}
