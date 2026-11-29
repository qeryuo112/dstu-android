package com.deepstudent.platform.network

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * S3.09 SSE and stream boundary hardening: byte slicing, explicit frame identity, immediate
 * frame delivery before a later error in the same read, protocol stop markers, and the
 * difference between a clean EOF, a peer disconnect and a local transport shutdown.
 */
class S309SseBoundaryTest {
    @Test
    fun randomSlicingDeliversTheSameFramesAsOneBuffer() {
        val expected = fields(SseDecoder().accept(RECORDING))
        val random = Random(309)
        repeat(64) {
            val decoder = SseDecoder()
            val events = mutableListOf<SseEvent>()
            var offset = 0
            while (offset < RECORDING.size) {
                val end = minOf(RECORDING.size, offset + random.nextInt(0, 9))
                events += decoder.accept(RECORDING, offset, end - offset)
                offset = end
            }
            assertEquals(expected, fields(events))
            assertEquals(SseEnd.TRUNCATED, decoder.finish())
        }
    }

    @Test
    fun explicitFrameIdIsSeparateFromTheInheritedCursor() {
        val input = "id: first\ndata: one\n\n" +
            "data: two\n\n" +
            "id\ndata: three\n\n" +
            "id: bad\u0000id\ndata: four\n\n" +
            "id: 9\ndata: five\n\n"
        val events = SseDecoder().accept(input.toByteArray(Charsets.UTF_8))
        // An empty id resets the cursor, and a NUL-bearing id is ignored, so the fourth frame
        // inherits "" instead of the stale first id.
        assertEquals(listOf("first", "first", "", "", "9"), events.map { it.lastEventId })
        assertEquals(listOf("first", null, "", null, "9"), events.map { it.explicitEventId })
        assertEquals(listOf("one", "two", "three", "four", "five"), events.map { it.data })
    }

    @Test
    fun unknownFieldAndCustomEventTypeAreDeliveredVerbatim() {
        val events = SseDecoder().accept("unknown: ignored\nevent: custom\ndata: payload\n\n".toByteArray(Charsets.UTF_8))
        assertEquals(listOf("payload"), events.map { it.data })
        assertEquals(listOf("custom"), events.map { it.type })
    }

    @Test
    fun frameDeliveredBeforeALaterErrorInTheSameReadIsNotDiscarded() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(eventStream(Buffer().writeUtf8("data: {first}\n\ndata: ").writeByte(0xff).writeUtf8("\n\n")))
            val events = mutableListOf<SseEvent>()
            OkHttpNetworkTransport().use { transport ->
                assertNetworkError(NetworkError.SSE_INVALID_UTF8) {
                    transport.streamSse(NetworkRequest(server.url("/").toString()), onEvent = { events += it })
                }
            }
            assertEquals(listOf("{first}"), events.map { it.data })
        }
    }

    @Test
    fun budgetOverflowKeepsFramesDeliveredEarlier() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(eventStream(Buffer().writeUtf8("data: ok\n\ndata: " + "x".repeat(64) + "\n\n")))
            val events = mutableListOf<SseEvent>()
            OkHttpNetworkTransport().use { transport ->
                assertNetworkError(NetworkError.SSE_TOO_LARGE) {
                    transport.streamSse(
                        NetworkRequest(server.url("/").toString()),
                        SseLimits(maxLineBytes = 32),
                        onEvent = { events += it },
                    )
                }
            }
            assertEquals(listOf("ok"), events.map { it.data })
        }
    }

    @Test
    fun stopMarkerEndsTheCallWithoutParsingTheRemainingBuffer() = runBlocking {
        MockWebServer().use { server ->
            val body = Buffer().writeUtf8("data: first\n\ndata: [DONE]\n\ndata: ").writeByte(0xff).writeUtf8("\n\n")
            server.enqueue(eventStream(body))
            val events = mutableListOf<SseEvent>()
            OkHttpNetworkTransport().use { transport ->
                val end = transport.streamSse(
                    NetworkRequest(server.url("/").toString()),
                    SseLimits(stopAfterEvent = { it.data == "[DONE]" }),
                    onEvent = { events += it },
                )
                assertEquals(SseEnd.COMPLETE, end)
            }
            assertEquals(listOf("first", "[DONE]"), events.map { it.data })
        }
    }

    @Test
    fun stopMarkerDoesNotWaitForThePeerToCloseTheSocket() = runBlocking {
        KeepOpenPeer("data: first\n\ndata: [DONE]\n\n").use { peer ->
            val events = mutableListOf<SseEvent>()
            OkHttpNetworkTransport().use { transport ->
                val end = withTimeout(5_000) {
                    transport.streamSse(
                        NetworkRequest(peer.url),
                        SseLimits(stopAfterEvent = { it.data == "[DONE]" }),
                        onEvent = { events += it },
                    )
                }
                assertEquals(SseEnd.COMPLETE, end)
            }
            assertEquals(listOf("first", "[DONE]"), events.map { it.data })
            assertTrue(peer.awaitPeerClosed())
        }
    }

    @Test
    fun cleanEofWithAnOpenFrameIsTruncatedAndDropsThatFrame() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: first\n\ndata: partial"),
            )
            val events = mutableListOf<SseEvent>()
            OkHttpNetworkTransport().use { transport ->
                val end = transport.streamSse(NetworkRequest(server.url("/").toString()), onEvent = { events += it })
                assertEquals(SseEnd.TRUNCATED, end)
            }
            assertEquals(listOf("first"), events.map { it.data })
        }
    }

    @Test
    fun peerDisconnectDuringTheBodyIsTruncatedNotCleanEof() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("data: first\n\ndata: unfinished")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            val events = mutableListOf<SseEvent>()
            OkHttpNetworkTransport().use { transport ->
                val end = transport.streamSse(NetworkRequest(server.url("/").toString()), onEvent = { events += it })
                assertEquals(SseEnd.TRUNCATED, end)
            }
            assertEquals(listOf("first"), events.map { it.data })
        }
    }

    @Test
    fun nonEventStreamContentTypeIsStillRejected() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{}"))
            OkHttpNetworkTransport().use { transport ->
                assertNetworkError(NetworkError.SSE_INVALID_CONTENT_TYPE) {
                    transport.streamSse(NetworkRequest(server.url("/").toString()), onEvent = {})
                }
            }
        }
    }

    @Test
    fun rejectedStatusBeforeAnyFrameStaysARejection() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody("private"))
            OkHttpNetworkTransport().use { transport ->
                val end = transport.streamSse(NetworkRequest(server.url("/").toString()), onEvent = { error("unexpected event") })
                assertEquals(SseEnd.REJECTED_HTTP_STATUS, end)
            }
        }
    }

    @Test
    fun failureBeforeAnyResponseStaysAConnectionFailure() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        OkHttpNetworkTransport().use { transport ->
            assertNetworkError(NetworkError.CONNECTION) {
                transport.streamSse(NetworkRequest("http://127.0.0.1:$closedPort/stream"), onEvent = {})
            }
        }
    }

    /**
     * One Content-Length body, so the client receives the whole payload in a single read. These
     * cases prove that an error after a completed frame does not discard that frame; a 1-byte
     * chunked body would not exercise the same-read condition.
     */
    private fun eventStream(body: Buffer) = MockResponse()
        .setHeader("Content-Type", "text/event-stream; charset=utf-8")
        .setBody(body)

    /** SseEvent intentionally redacts its payload, so compare the framing fields explicitly. */
    private fun fields(events: List<SseEvent>): List<List<String>> =
        events.map { listOf(it.data, it.type, it.lastEventId, it.explicitEventId ?: "<none>") }

    private companion object {
        val RECORDING: ByteArray by lazy {
            val hex = S309SseBoundaryTest::class.java.getResourceAsStream("/s1-07/sse-recording.hex")!!
                .bufferedReader().use { it.readText().trim() }
            hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
    }
}

/** Minimal peer that keeps the connection open after writing a complete SSE body. */
private class KeepOpenPeer(body: String) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val socket = AtomicReference<Socket?>()
    private val released = CountDownLatch(1)
    private val failure = AtomicReference<Throwable?>()
    val url = "http://127.0.0.1:${server.localPort}/stream"

    private val worker = thread(name = "s309-keep-open-peer") {
        try {
            server.accept().use { peer ->
                socket.set(peer)
                peer.soTimeout = 8000
                val input = peer.getInputStream()
                readHeaders(input)
                val output = peer.getOutputStream()
                output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n".toByteArray())
                output.write(body.toByteArray(Charsets.UTF_8))
                output.flush()
                // The client must stop reading at the marker without waiting for this close.
                if (input.read() == -1) released.countDown()
            }
        } catch (caught: Exception) {
            failure.set(caught)
            released.countDown()
        }
    }

    private fun readHeaders(input: java.io.InputStream) {
        var tail = ""
        while (!tail.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) return
            tail = (tail + next.toChar()).takeLast(4)
        }
    }

    suspend fun awaitPeerClosed(): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val observed = released.await(5, TimeUnit.SECONDS)
        failure.get()?.let { throw AssertionError("keep-open peer failed", it) }
        observed
    }

    override fun close() {
        socket.get()?.close()
        server.close()
        worker.join(9000)
        check(!worker.isAlive) { "keep-open peer did not stop" }
    }
}
