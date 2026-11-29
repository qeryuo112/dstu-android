package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.platform.network.NetworkError
import com.deepstudent.platform.network.NetworkException
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class NetworkChatStreamTest {
    @Test fun loopbackSseDecodesRealNetworkEventsAndRequestBody() = runTest {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"中\"}}]}\n\n" +
                        "data: {\"delta\":\"文\"}\n\ndata: [DONE]\n\n",
                ),
            )
            OkHttpNetworkTransport().use { network ->
                val text = StringBuilder()
                NetworkChatStream(network, true).collect(ChatStreamRequest(server.url("/sse").toString(), "消息")) {
                    text.append(it)
                }
                assertEquals("中文", text.toString())
                assertTrue(server.takeRequest().body.readUtf8().contains("消息"))
            }
        }
    }

    @Test fun cleartextIsRejectedByDefaultBeforeNetworkRequest() = runTest {
        OkHttpNetworkTransport().use { network ->
            try {
                NetworkChatStream(network).collect(ChatStreamRequest("http://127.0.0.1:1/sse", "message")) {}
                error("cleartext accepted")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun cleanEofWithoutDoneIsAnUpstreamInterruption() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream").setBody("data: {\"delta\":\"part\"}\n\n"),
            )
            val text = StringBuilder()
            OkHttpNetworkTransport().use { network ->
                val failure = runCatching {
                    NetworkChatStream(network, true)
                        .collect(ChatStreamRequest(server.url("/sse").toString(), "message")) { text.append(it) }
                }.exceptionOrNull()
                assertTrue("expected an interruption, got $failure", failure is RuntimeTaskInterruptedException)
            }
            assertEquals("part", text.toString())
        }
    }

    @Test fun peerDisconnectMidBodyIsAnInterruptionAndKeepsDeliveredText() = runBlocking {
        TruncatingPeer(
            "data: {\"delta\":\"kept\"}\n\ndata: {\"delta\":\"lo",
        ).use { peer ->
            val text = StringBuilder()
            OkHttpNetworkTransport().use { network ->
                val failure = runCatching {
                    NetworkChatStream(network, true)
                        .collect(ChatStreamRequest(peer.url, "message")) { text.append(it) }
                }.exceptionOrNull()
                assertTrue("expected an interruption, got $failure", failure is RuntimeTaskInterruptedException)
            }
            assertEquals("kept", text.toString())
        }
    }

    @Test fun invalidUtf8StaysAFrameErrorNotAnInterruption() = runBlocking {
        MockWebServer().use { server ->
            val body = Buffer().writeUtf8("data: {\"delta\":\"ok\"}\n\ndata: ").writeByte(0xff).writeUtf8("\n\n")
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body))
            val text = StringBuilder()
            OkHttpNetworkTransport().use { network ->
                val failure = runCatching {
                    NetworkChatStream(network, true)
                        .collect(ChatStreamRequest(server.url("/sse").toString(), "message")) { text.append(it) }
                }.exceptionOrNull()
                assertEquals(NetworkError.SSE_INVALID_UTF8, (failure as NetworkException).error)
            }
            assertEquals("ok", text.toString())
        }
    }

    @Test fun rejectedStatusStaysARejectionNotAnInterruption() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody("private"))
            OkHttpNetworkTransport().use { network ->
                val failure = runCatching {
                    NetworkChatStream(network, true)
                        .collect(ChatStreamRequest(server.url("/sse").toString(), "message")) {}
                }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                assertFalse(failure is RuntimeTaskInterruptedException)
            }
        }
    }

    @Test fun doneMarkerStopsTheStreamAndItsSuffixIsNeverDecoded() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"delta\":\"first\"}\n\ndata: [DONE]\n\ndata: {\"delta\":\"after-done\"}\n\n"),
            )
            val text = StringBuilder()
            OkHttpNetworkTransport().use { network ->
                NetworkChatStream(network, true)
                    .collect(ChatStreamRequest(server.url("/sse").toString(), "message")) { text.append(it) }
            }
            assertEquals("first", text.toString())
        }
    }
}

/**
 * Loopback peer that writes a complete SSE prefix and then closes the socket mid-body without
 * a terminating chunk, so the client sees a genuine broken body after accepting a frame.
 */
private class TruncatingPeer(private val payload: String) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val socket = AtomicReference<Socket?>()
    private val failure = AtomicReference<Throwable?>()
    val url = "http://127.0.0.1:${server.localPort}/sse"

    private val worker = thread(name = "s309-truncating-peer") {
        try {
            server.accept().use { peer ->
                socket.set(peer)
                peer.soTimeout = 8000
                readHeaders(peer.getInputStream())
                val output = peer.getOutputStream()
                output.write(
                    (
                        "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                            "Transfer-Encoding: chunked\r\n\r\n" +
                            Integer.toHexString(payload.toByteArray(Charsets.UTF_8).size) + "\r\n" + payload + "\r\n"
                        ).toByteArray(),
                )
                output.flush()
            }
        } catch (caught: Exception) {
            failure.set(caught)
        }
    }

    private fun readHeaders(input: InputStream) {
        var tail = ""
        while (!tail.endsWith("\r\n\r\n")) {
            val next = input.read()
            if (next < 0) return
            tail = (tail + next.toChar()).takeLast(4)
        }
    }

    override fun close() {
        socket.get()?.close()
        server.close()
        worker.join(9000)
        check(!worker.isAlive) { "truncating peer did not stop" }
        failure.get()?.let { throw AssertionError("truncating peer failed", it) }
    }
}
