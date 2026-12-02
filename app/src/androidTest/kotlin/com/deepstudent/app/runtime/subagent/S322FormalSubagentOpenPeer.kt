package com.deepstudent.app.runtime.subagent

import com.deepstudent.core.common.json.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Serves the parent and held child on the same loopback origin; confirms client EOF before test cleanup. */
internal class S322FormalSubagentOpenPeer(private val parentFrames: List<String>) : AutoCloseable {
    private val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
    val origin = "http://127.0.0.1:${server.localPort}"
    private val attempts = AtomicInteger()
    val requestCount: Int get() = attempts.get()
    private val active = AtomicReference<Socket?>()
    private val parent = CompletableDeferred<JsonValue.Object>()
    private val child = CompletableDeferred<JsonValue.Object>()
    private val disconnect = CompletableDeferred<Boolean>()
    private val worker: Thread

    init {
        val proxies = ProxySelector.getDefault()?.select(URI("$origin/v1/chat/completions"))
        if (proxies != null && (proxies.isEmpty() || proxies.any { it.type() != Proxy.Type.DIRECT })) {
            server.close()
            error("the fixture requires a direct loopback connection")
        }
        server.soTimeout = 20_000
        worker = thread(name = "s322-held-loopback", isDaemon = true) { serve() }
    }

    suspend fun parentRequest() = withTimeout(12_000) { parent.await() }
    suspend fun childRequest() = withTimeout(12_000) { child.await() }
    suspend fun disconnected() = withTimeout(12_000) { disconnect.await() }

    private fun serve() {
        try {
            accept { socket, input ->
                val request = input.request()
                val body = S322FormalSubagentFrames.sseBody(parentFrames).encodeToByteArray()
                val out = socket.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                out.write(headers.encodeToByteArray())
                out.write(body)
                out.flush()
                parent.complete(request)
            }
            accept { socket, input ->
                val request = input.request()
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n".encodeToByteArray())
                    flush()
                }
                child.complete(request)
                disconnect.complete(clientClosed(input))
            }
            while (!server.isClosed) accept { _, _ -> Unit }
        } catch (failure: Exception) {
            parent.completeExceptionally(failure)
            child.completeExceptionally(failure)
            disconnect.completeExceptionally(failure)
        }
    }

    private fun clientClosed(input: BufferedInputStream): Boolean = try {
        input.read() == -1
    } catch (reset: SocketException) {
        reset.message?.contains("reset", ignoreCase = true) == true
    }

    private fun accept(handle: (Socket, BufferedInputStream) -> Unit) {
        server.accept().use { socket ->
            active.set(socket)
            attempts.incrementAndGet()
            socket.soTimeout = 15_000
            handle(socket, socket.getInputStream().buffered())
        }
    }

    override fun close() {
        server.close()
        active.get()?.close()
        worker.join(2_000)
        check(!worker.isAlive) { "held loopback fixture did not stop" }
    }
}

private fun BufferedInputStream.request(): JsonValue.Object {
    check(line() == "POST /v1/chat/completions HTTP/1.1")
    val headers = linkedMapOf<String, String>()
    repeat(100) {
        val line = line()
        if (line.isEmpty()) {
            check("authorization" !in headers && "x-api-key" !in headers)
            val size = headers.getValue("content-length").toInt()
            check(size in 1..262_144)
            val bytes = ByteArray(size)
            java.io.DataInputStream(this).readFully(bytes)
            return JsonValue.parseObject(bytes.decodeToString())
        }
        val split = line.indexOf(':')
        check(split > 0)
        val name = line.substring(0, split).lowercase(Locale.ROOT)
        check(headers.put(name, line.substring(split + 1).trim()) == null)
    }
    error("loopback request exceeded the header limit")
}

private fun BufferedInputStream.line(): String {
    val bytes = ByteArrayOutputStream()
    repeat(16_384) {
        val byte = read()
        check(byte >= 0)
        if (byte == '\n'.code) return bytes.toString(Charsets.US_ASCII.name()).removeSuffix("\r")
        bytes.write(byte)
    }
    error("loopback header line exceeded the limit")
}
