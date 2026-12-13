package com.deepstudent.app.workspace

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

internal data class S329RequestReceipt(
    val requestCount: Int,
    val inputEventSequence: List<String>,
    val contentLength: Int,
    val requestBodyBytes: Int,
    val endpointPathValid: Boolean,
    val contentLengthValid: Boolean,
    val streamEnabled: Boolean,
    val modelValid: Boolean,
    val promptValid: Boolean,
    val toolsOmitted: Boolean,
    val authorizationHeaderAbsent: Boolean,
    val apiKeyHeaderAbsent: Boolean,
    val responseChunkCount: Int,
    val responseBodyBytes: Int,
)

internal class S329StreamLoopback : AutoCloseable {
    private val acceptedRequests = AtomicInteger()

    @Volatile private var activeSocket: Socket? = null
    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1)
        soTimeout = REQUEST_TIMEOUT_MS
    }
    val port: Int get() = server.localPort
    fun acceptedRequestCount(): Int = acceptedRequests.get()

    fun serve(index: Int, trace: S329StreamFrameTrace): S329RequestReceipt {
        val startedAt = System.nanoTime()
        try {
            server.accept().use { socket ->
                activeSocket = socket
                val requestCount = acceptedRequests.incrementAndGet()
                socket.soTimeout = REQUEST_TIMEOUT_MS
                val request = readRequest(socket.getInputStream())
                validateRequest(request)
                val output = socket.getOutputStream()
                output.write(RESPONSE_HEADERS)
                output.flush()
                val writer = S329ChunkWriter(output)
                val bodyFrames = sseRecords()
                val inputEventSequence = mutableListOf<String>()
                for ((position, record) in bodyFrames.withIndex()) {
                    writer.write(record)
                    inputEventSequence.add(sentEventLabel(record))
                    when (position) {
                        UNIQUE_FIRST -> runBlocking { withTimeout(PRESENTATION_TIMEOUT_MS) { trace.awaitConfirmedPresented(1) } }
                        UNIQUE_SECOND -> runBlocking { withTimeout(PRESENTATION_TIMEOUT_MS) { trace.awaitConfirmedPresented(2) } }
                        UNIQUE_THIRD -> runBlocking { withTimeout(PRESENTATION_TIMEOUT_MS) { trace.awaitConfirmedPresented(3) } }
                    }
                }
                writer.finish()
                output.flush()
                val receipt = S329RequestReceipt(
                    requestCount = requestCount,
                    inputEventSequence = inputEventSequence.toList(),
                    contentLength = request.contentLength,
                    requestBodyBytes = request.body.size,
                    endpointPathValid = request.method == "POST" && request.path == EXPECTED_PATH,
                    contentLengthValid = request.contentLength == request.body.size && request.transferEncoding == null,
                    streamEnabled = request.json.optBoolean("stream", false),
                    modelValid = request.json.optString("model") == MODEL,
                    promptValid = request.json.optJSONArray("messages")?.let { messages ->
                        val item = messages.optJSONObject(messages.length() - 1)
                        val content = item?.opt("content") as? String
                        val query = "<user_query>\n$PROMPT\n</user_query>"
                        val injected = content?.startsWith("$query\n\n<injected_context>\n") == true &&
                            content.endsWith("\n</injected_context>")
                        item?.optString("role") == "user" && (content == query || injected)
                    } ?: false,
                    toolsOmitted = !request.json.has("tools") && !request.json.has("tool_choice"),
                    authorizationHeaderAbsent = request.headers.keys.none { it.equals("authorization", ignoreCase = true) },
                    apiKeyHeaderAbsent = request.headers.keys.none {
                        it.equals("api-key", ignoreCase = true) || it.equals("x-api-key", ignoreCase = true)
                    },
                    responseChunkCount = writer.chunkCount,
                    responseBodyBytes = writer.bodyBytes,
                )
                check(receipt.endpointPathValid) { "S329_HTTP_ENDPOINT_INVALID" }
                check(receipt.contentLengthValid && receipt.requestBodyBytes in 1..MAX_REQUEST_BYTES) { "S329_HTTP_BODY_LENGTH_INVALID" }
                check(receipt.streamEnabled && receipt.modelValid && receipt.promptValid) { "S329_HTTP_BODY_PROFILE_INVALID" }
                check(receipt.toolsOmitted && receipt.authorizationHeaderAbsent && receipt.apiKeyHeaderAbsent) {
                    "S329_HTTP_AUTH_OR_TOOLS_PRESENT"
                }
                check(receipt.responseChunkCount > 0 && receipt.responseBodyBytes == CORPUS_BYTES.size) {
                    "S329_HTTP_RESPONSE_CHUNKING_INVALID"
                }
                check(receipt.inputEventSequence == EXPECTED_INPUT_EVENT_SEQUENCE) {
                    "S329_HTTP_INPUT_EVENT_SEQUENCE_INVALID"
                }
                return receipt
            }
        } catch (failure: Exception) {
            val code = SAFE_ERROR_CODE.find(failure.message.orEmpty())?.value ?: "S329_LOOPBACK_ERROR"
            val line = failure.stackTrace.firstOrNull { it.fileName == "S329StreamLoopback.kt" }?.lineNumber ?: 41
            throw IllegalStateException(
                "S329_LOOPBACK_STAGE_${index}_CODE_${code}_AT_S329StreamLoopback.kt:${line}_ELAPSED_${elapsedMs(startedAt)}MS",
            )
        } finally {
            activeSocket = null
        }
    }

    override fun close() {
        runCatching { activeSocket?.close() }
        server.close()
    }

    private fun readRequest(input: InputStream): S329HttpRequest {
        val requestLine = input.readAsciiLine(MAX_HEADER_LINE_BYTES)
        val parts = requestLine.split(' ', limit = 3)
        check(parts.size == 3 && parts[2] == "HTTP/1.1") { "S329_HTTP_REQUEST_LINE_INVALID" }
        val headers = linkedMapOf<String, String>()
        var headerBytes = requestLine.length
        while (true) {
            val line = input.readAsciiLine(MAX_HEADER_LINE_BYTES)
            headerBytes += line.length + 2
            check(headerBytes <= MAX_HEADER_BYTES) { "S329_HTTP_HEADERS_TOO_LARGE" }
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            check(separator > 0) { "S329_HTTP_HEADER_INVALID" }
            val key = line.substring(0, separator).trim()
            check(headers.keys.none { it.equals(key, ignoreCase = true) }) { "S329_HTTP_DUPLICATE_HEADER" }
            headers[key] = line.substring(separator + 1).trim()
        }
        val lengthHeader = headers.entries.firstOrNull { it.key.equals("content-length", ignoreCase = true) }?.value
        val length = lengthHeader?.toIntOrNull() ?: error("S329_HTTP_CONTENT_LENGTH_MISSING")
        check(length in 1..MAX_REQUEST_BYTES) { "S329_HTTP_CONTENT_LENGTH_INVALID" }
        val body = ByteArray(length)
        var offset = 0
        while (offset < body.size) {
            val read = input.read(body, offset, body.size - offset)
            check(read > 0) { "S329_HTTP_REQUEST_BODY_TRUNCATED" }
            offset += read
        }
        val json = JSONObject(body.toString(Charsets.UTF_8))
        val transferEncoding = headers.entries.firstOrNull { it.key.equals("transfer-encoding", ignoreCase = true) }?.value
        return S329HttpRequest(parts[0], parts[1], headers, length, body, json, transferEncoding)
    }

    private fun validateRequest(request: S329HttpRequest) {
        check(request.method == "POST" && request.path == EXPECTED_PATH) { "S329_HTTP_ENDPOINT_INVALID" }
        check(request.transferEncoding == null && request.contentLength == request.body.size) { "S329_HTTP_CONTENT_LENGTH_INVALID" }
    }

    private data class S329HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val contentLength: Int,
        val body: ByteArray,
        val json: JSONObject,
        val transferEncoding: String?,
    )

    private class S329ChunkWriter(private val output: OutputStream) {
        var chunkCount = 0
            private set
        var bodyBytes = 0
            private set

        fun write(bytes: ByteArray) {
            var offset = 0
            while (offset < bytes.size) {
                val count = minOf(CHUNK_WIDTH_BYTES, bytes.size - offset)
                check(count == CHUNK_WIDTH_BYTES) { "S329_SSE_RECORD_NOT_CHUNK_ALIGNED" }
                output.write("${count.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                output.write(bytes, offset, count)
                output.write(CRLF)
                output.flush()
                chunkCount++
                bodyBytes += count
                offset += count
            }
        }

        fun finish() {
            output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        }
    }

    companion object {
        const val MODEL = "fixture-s329"
        const val PROMPT = "fixed synthetic stream update"
        const val EXPECTED_PATH = "/v1/chat/completions"
        const val CHUNK_WIDTH_BYTES = 7
        const val MAX_REQUEST_BYTES = 64 * 1024
        const val MAX_HEADER_LINE_BYTES = 8 * 1024
        const val MAX_HEADER_BYTES = 64 * 1024
        const val REQUEST_TIMEOUT_MS = 45_000
        const val PRESENTATION_TIMEOUT_MS = 45_000L
        const val UNIQUE_FIRST = 0
        const val UNIQUE_SECOND = 1
        const val UNIQUE_THIRD = 3
        val EXPECTED_INPUT_EVENT_SEQUENCE = listOf("1", "2", "2", "3", "4", "DONE")
        private val SAFE_ERROR_CODE = Regex("S329_[A-Z0-9_]+")
        val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
        val RESPONSE_HEADERS = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream; charset=utf-8\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val FRAME_BYTES = listOf(
            sseFrame("1", """{"choices":[{"delta":{"content":"星"}}]}"""),
            sseFrame("2", """{"choices":[{"delta":{"content":"河"}}]}"""),
            sseFrame("2", """{"choices":[{"delta":{"content":"河"}}]}"""),
            sseFrame("3", """{"choices":[{"delta":{"content":"河"}}]}"""),
            sseFrame("4", """{"choices":[{"delta":{},"finish_reason":"stop"}]}"""),
            sseFrame(null, "[DONE]"),
        )
        val CORPUS_RECORDS = alignRecords(FRAME_BYTES)
        val CORPUS_BYTES = CORPUS_RECORDS.fold(ByteArrayOutputStream()) { output, record ->
            output.write(record)
            output
        }.toByteArray()
        val CORPUS_SHA256 = MessageDigest.getInstance("SHA-256")
            .digest(CORPUS_BYTES).joinToString("") { "%02x".format(it) }

        fun corpusSha256(): String = CORPUS_SHA256

        private fun sseRecords(): List<ByteArray> = CORPUS_RECORDS

        private fun sentEventLabel(record: ByteArray): String {
            val lines = record.toString(Charsets.UTF_8).lineSequence().toList()
            return lines.firstOrNull { it.startsWith("id: ") }?.substringAfter("id: ")
                ?: if (lines.any { it == "data: [DONE]" }) "DONE" else error("S329_SSE_EVENT_ID_MISSING")
        }

        private fun sseFrame(id: String?, data: String): ByteArray = buildString {
            if (id != null) append("id: ").append(id).append('\n')
            append("data: ").append(data).append("\n\n")
        }.toByteArray(Charsets.UTF_8)

        private fun alignRecords(frames: List<ByteArray>): List<ByteArray> {
            var offset = 0
            return frames.map { frame ->
                var commentLength = 0
                while ((offset + commentLength + 2 + frame.size) % CHUNK_WIDTH_BYTES != 0) commentLength++
                val prefix = ":${"p".repeat(commentLength)}\n".toByteArray(Charsets.US_ASCII)
                val record = prefix + frame
                offset += record.size
                check(offset % CHUNK_WIDTH_BYTES == 0) { "S329_SSE_FRAME_ALIGNMENT_INVALID" }
                record
            }
        }

        private fun InputStream.readAsciiLine(limit: Int): String {
            val line = ByteArrayOutputStream()
            while (line.size() <= limit) {
                val next = read()
                check(next >= 0) { "S329_HTTP_HEADER_EOF" }
                if (next == '\n'.code) {
                    val bytes = line.toByteArray()
                    val size = if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                    return bytes.copyOf(size).toString(Charsets.US_ASCII)
                }
                line.write(next)
            }
            error("S329_HTTP_HEADER_LINE_TOO_LONG")
        }

        private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt).coerceAtLeast(0L) / 1_000_000L
    }
}
