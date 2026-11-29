package com.deepstudent.services.providers.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import java.security.MessageDigest

/**
 * Idempotence gate for repeated delivery of one SSE frame inside a single logical reply.
 *
 * The frozen desktop has no cursor-resume contract: `host/platform/util/sse-buffer.ts`
 * (e6b2657fd59014a73f5bbb1d14c2db732cf23e87) keeps `event:` metadata but never exposes
 * `id:` as a resume cursor, and `host/plugins/llm/src/model2_transport.ts` reconnects by
 * restarting the whole request (`stream_reconnect`) instead of sending `Last-Event-ID`.
 * Operit `OpenAIProvider.kt::processStreamingResponse` also reads only `data:` lines and
 * retries the entire request after rolling back already-received text. This gate is scoped
 * to one response; it suppresses redelivery without resuming or retrying a request.
 *
 * Usage (per logical stream, before decoding one frame):
 * ```
 * if (gate.accept(frameExplicitEventId, frameType, frameData)) decoder.accept(frame)
 * ```
 *
 * [accept] must receive only the id that belongs to the current frame. A decoder that
 * inherits the previous `id:` value (classic SSE last-event-id semantics) must pass `null`
 * for frames without their own id; inherited ids are never deduplicated here.
 *
 * Contract:
 * - `null`, empty or NUL-containing ids are untrusted: the frame always passes and costs
 *   no memory. Content, text, tool ids and whole replies are never used as identity.
 * - A frame is dropped only when the same explicit id, SSE event type and raw payload were
 *   already accepted on this gate. The same id with any different bytes, a different id
 *   with the same text, or the same payload under another type still pass.
 * - A frame is judged as a whole before decoding, so one frame carrying several normalized
 *   events is stored and replayed atomically; ordering, unknown ids and out-of-order ids are
 *   not interpreted. A used cursor that reappears with different data is preserved.
 * - Only a fixed 128-bit SHA-256 prefix is retained (two longs per frame). Raw ids, event
 *   names and payloads are never stored or logged.
 * - The index is allocated lazily on the first trusted id and grows by rehashing. When the
 *   number of distinct remembered frames reaches [capacity], a new distinct frame raises
 *   [ProviderFrameReplayCapacityException]; remembered frames are not silently evicted and
 *   performance-limited streams must be handled by the caller as a real failure.
 */
class ProviderFrameReplay(val capacity: Int = DEFAULT_CAPACITY, private val logger: Logger = NoopLogger) {
    init {
        require(capacity in 1..MAX_CAPACITY) { "invalid frame replay capacity" }
    }

    private val digest = MessageDigest.getInstance("SHA-256")
    private val maxSlots = nextPowerOfTwo(capacity * 2)
    private var slots = 0
    private var keys: LongArray? = null
    private var used: BooleanArray? = null
    private var remembered = 0
    private var duplicates = 0L

    /** Number of distinct frames currently remembered. */
    val rememberedFrames: Int
        get() = synchronized(this) { remembered }

    /** Number of exact repeated frames rejected since construction. */
    val duplicateFrames: Long
        get() = synchronized(this) { duplicates }

    /**
     * Returns `true` when the frame must be decoded, `false` when it is an exact repeat of a
     * frame already accepted with the same explicit id, type and payload.
     *
     * @param explicitEventId id carried by this frame; pass `null` when the frame had none
     *   (never an inherited last-event-id). Empty or NUL-containing ids are untrusted too.
     * @param type SSE event type as delivered by the network `SseEvent` contract, where an
     *   absent `event:` field is already normalized to `message`; this value is deliberately
     *   not re-normalized so the gate stays independent of the network module.
     * @param data full `data:` payload of the frame, before any event normalization.
     */
    fun accept(explicitEventId: String?, type: String, data: String): Boolean {
        val id = explicitEventId ?: return true
        if (id.isEmpty() || id.indexOf('\u0000') >= 0) return true
        synchronized(this) { return admit(id, type, data) }
    }

    override fun toString(): String = "ProviderFrameReplay(capacity=$capacity, remembered=$rememberedFrames, duplicates=$duplicateFrames)"

    /** Test/diagnostic view: zero until the first frame with a trusted explicit id. */
    internal val trackingSlots: Int
        get() = synchronized(this) { slots }

    private fun admit(id: String, type: String, data: String): Boolean {
        val fingerprint = fingerprint(id, type, data)
        if (slots == 0) openTable()
        if (remembered + 1 > slots / 2 && slots < maxSlots) grow()
        val keys = checkNotNull(keys)
        val used = checkNotNull(used)
        val mask = slots - 1
        var slot = indexOf(fingerprint, mask)
        while (used[slot]) {
            val offset = slot * 2
            if (keys[offset] == fingerprint.first && keys[offset + 1] == fingerprint.second) {
                duplicates++
                record(LogLevel.DEBUG, EVENT_DUPLICATE, "duplicates" to duplicates, "remembered" to remembered.toLong())
                return false
            }
            slot = (slot + 1) and mask
        }
        if (remembered == capacity) {
            record(LogLevel.ERROR, EVENT_CAPACITY_EXCEEDED, "capacity" to capacity.toLong(), "remembered" to remembered.toLong())
            throw ProviderFrameReplayCapacityException(capacity)
        }
        used[slot] = true
        keys[slot * 2] = fingerprint.first
        keys[slot * 2 + 1] = fingerprint.second
        remembered++
        return true
    }

    private fun openTable() {
        slots = minOf(INITIAL_SLOTS, maxSlots)
        keys = LongArray(slots * 2)
        used = BooleanArray(slots)
        record(LogLevel.DEBUG, EVENT_TRACKING, "capacity" to capacity.toLong(), "slots" to slots.toLong())
    }

    private fun grow() {
        val next = minOf(slots * 2, maxSlots)
        if (next == slots) return
        val previous = checkNotNull(keys)
        val previousUsed = checkNotNull(used)
        val grown = LongArray(next * 2)
        val grownUsed = BooleanArray(next)
        keys = grown
        used = grownUsed
        val mask = next - 1
        for (slot in 0 until slots) {
            if (!previousUsed[slot]) continue
            insert(previous[slot * 2], previous[slot * 2 + 1], mask)
        }
        slots = next
        record(LogLevel.DEBUG, EVENT_GROWN, "slots" to slots.toLong(), "remembered" to remembered.toLong())
    }

    private fun insert(first: Long, second: Long, mask: Int) {
        val keys = checkNotNull(keys)
        val used = checkNotNull(used)
        var slot = indexOf(Fingerprint(first, second), mask)
        while (used[slot]) slot = (slot + 1) and mask
        used[slot] = true
        keys[slot * 2] = first
        keys[slot * 2 + 1] = second
    }

    /**
     * Domain-separated, length-prefixed fingerprint. Length prefixes make field boundaries
     * unambiguous, so `id="ab", type="c"` cannot collide with `id="a", type="bc"`. The
     * payload is encoded once per frame and never retained.
     */
    private fun fingerprint(id: String, type: String, data: String): Fingerprint {
        digest.reset()
        digest.update(DOMAIN)
        updateField(id)
        updateField(type)
        updateField(data)
        val bytes = digest.digest()
        return Fingerprint(readLong(bytes, 0), readLong(bytes, 8))
    }

    private fun updateField(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        digest.update((bytes.size ushr 24).toByte())
        digest.update((bytes.size ushr 16).toByte())
        digest.update((bytes.size ushr 8).toByte())
        digest.update(bytes.size.toByte())
        digest.update(bytes)
    }

    private fun indexOf(fingerprint: Fingerprint, mask: Int): Int {
        val mixed = fingerprint.first * GOLDEN_GAMMA + fingerprint.second
        return (mixed xor (mixed ushr 32)).toInt() and mask
    }

    private fun record(level: LogLevel, event: String, vararg fields: Pair<String, Long>) {
        val builder = JsonValue.Object.Builder()
            .put("owner", "services/providers")
            .put("category", CATEGORY)
        for ((key, value) in fields) builder.put(key, value)
        runCatching { logger.log(LogRecord(level, event, fields = builder.build())) }
    }

    private data class Fingerprint(val first: Long, val second: Long)

    companion object {
        /**
         * Distinct id-bearing frames a single logical stream may remember before failing.
         * Sized so worst-case storage stays near 0.5 MiB (32,768 slots x 16-byte keys plus
         * one flag byte); ordinary replies allocate only the 64-slot starting table.
         */
        const val DEFAULT_CAPACITY = 16_384

        /** Upper bound accepted from callers that explicitly configure a larger budget. */
        const val MAX_CAPACITY = 65_536

        private const val INITIAL_SLOTS = 64
        private const val GOLDEN_GAMMA = -0x61c8864680b583ebL
        private const val CATEGORY = "frame_replay"
        private const val EVENT_TRACKING = "providers.frame_replay.tracking"
        private const val EVENT_GROWN = "providers.frame_replay.grown"
        private const val EVENT_DUPLICATE = "providers.frame_replay.duplicate"
        private const val EVENT_CAPACITY_EXCEEDED = "providers.frame_replay.capacity_exceeded"
        private val DOMAIN = "dstu.provider.frame-replay.v1".toByteArray(Charsets.US_ASCII)

        private fun nextPowerOfTwo(value: Int): Int {
            var result = 1
            while (result < value) result = result shl 1
            return result
        }

        private fun readLong(bytes: ByteArray, offset: Int): Long {
            var value = 0L
            for (index in offset until offset + 8) value = (value shl 8) or (bytes[index].toLong() and 0xff)
            return value
        }
    }
}

/**
 * Raised when a logical stream carries more distinct id-bearing frames than
 * [ProviderFrameReplay.capacity]. The message and [capacity] are fixed metadata; no frame
 * content, id or digest is exposed. Callers must fail the stream instead of forgetting
 * frames or pretending success.
 */
class ProviderFrameReplayCapacityException(val capacity: Int) : IllegalStateException("provider frame replay capacity exceeded")
