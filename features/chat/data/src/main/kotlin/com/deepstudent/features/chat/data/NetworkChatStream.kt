package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.chat.api.ChatStreamTransport
import com.deepstudent.platform.network.NetworkHeader
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.platform.network.SseEnd
import com.deepstudent.platform.network.SseLimits
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import java.net.URI

/**
 * Minimal SSE transport, not a provider credential store or full chat-turn pipeline.
 *
 * The protocol terminator is delivered by the decoder as a normal frame and stops the read, so
 * a peer that keeps the socket open after `[DONE]` still completes. A successful response whose
 * body ends without the terminator, or whose body is cut off before it, is an upstream
 * interruption and raises [RuntimeTaskInterruptedException]; the task owner settles it as
 * interrupted without inventing a business fact. Frame errors (invalid UTF-8, budget overruns),
 * rejected HTTP statuses, an invalid content type and failures before a response exists keep
 * their hard-failure classification.
 */
class NetworkChatStream(private val network: NetworkTransport, private val allowLoopback: Boolean = false) : ChatStreamTransport {
    override suspend fun collect(request: ChatStreamRequest, emit: suspend (String) -> Unit) {
        validateEndpoint(request.endpoint)
        val body = JsonValue.Object.Builder().put("prompt", request.prompt).put("stream", true).build()
        var done = false
        val end = network.streamSse(
            NetworkRequest(
                request.endpoint,
                "POST",
                listOf(NetworkHeader("Content-Type", "application/json")),
                body.literal().toByteArray(Charsets.UTF_8),
            ),
            SseLimits(stopAfterEvent = { event -> event.data.trim() == DONE }),
        ) { event ->
            if (event.data.trim() == DONE) {
                done = true
            } else if (event.data.isNotBlank()) {
                check(!done) { "data after stream completion" }
                decodeDelta(event.data)?.let { emit(it) }
            }
        }
        check(end != SseEnd.REJECTED_HTTP_STATUS) { "incomplete chat stream" }
        if (end == SseEnd.TRUNCATED || !done) throw RuntimeTaskInterruptedException()
    }

    private fun validateEndpoint(endpoint: String) {
        val uri = URI(endpoint)
        val loopback = allowLoopback && uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost", "[::1]")
        require((uri.scheme == "https" || loopback) && uri.host != null)
        require(uri.rawUserInfo == null && uri.rawFragment == null && uri.rawQuery == null)
    }

    private companion object {
        const val DONE = "[DONE]"
    }
}

internal fun decodeDelta(data: String): String? {
    val event = JsonValue.parseObject(data)
    (event["delta"] as? JsonValue.Text)?.let { return it.value }
    val choices = (event["choices"] as? JsonValue.Array)?.values ?: return null
    val choice = choices.firstOrNull() as? JsonValue.Object ?: return null
    val delta = choice["delta"] as? JsonValue.Object ?: return null
    return (delta["content"] as? JsonValue.Text)?.value
}
