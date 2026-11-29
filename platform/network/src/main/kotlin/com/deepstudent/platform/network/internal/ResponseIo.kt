package com.deepstudent.platform.network.internal

import com.deepstudent.platform.network.HttpLimits
import com.deepstudent.platform.network.NetworkError
import com.deepstudent.platform.network.NetworkException
import com.deepstudent.platform.network.SseDecoder
import com.deepstudent.platform.network.SseEnd
import com.deepstudent.platform.network.SseEvent
import com.deepstudent.platform.network.SseLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            val error = if (e is ProxyAuthenticationRequired) NetworkError.PROXY_AUTHENTICATION else NetworkError.CONNECTION
            continuation.resumeWithException(NetworkException(error))
        }

        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response) { _, unclaimed, _ -> unclaimed.close() }
        }
    })
}

internal suspend fun readHttpBody(response: Response, limits: HttpLimits): ByteArray {
    val body = response.body ?: return ByteArray(0)
    if (body.contentLength() > limits.maxResponseBytes) throw NetworkException(NetworkError.RESPONSE_TOO_LARGE)
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    val input = body.byteStream()
    while (true) {
        val count = input.readCancellable(buffer)
        if (count == -1) return output.toByteArray()
        if (count > limits.maxResponseBytes - output.size()) throw NetworkException(NetworkError.RESPONSE_TOO_LARGE)
        output.write(buffer, 0, count)
    }
}

/**
 * Reads one SSE body byte by byte so a completed frame is delivered before any later byte in
 * the same read is examined. A decoder error therefore never discards frames already handed to
 * [onEvent], and a protocol stop marker ends the call without parsing the rest of the buffer.
 *
 * A connection failure raised by the response-body read itself ends the call as
 * [SseEnd.TRUNCATED]: the peer broke an already accepted successful response, which is an
 * interrupted body rather than a clean EOF or a pre-connect network failure. A local transport
 * shutdown ([closedLocally]) is not a peer interruption and keeps [NetworkError.CONNECTION].
 * Errors raised by [onEvent] are not caught here, so a sink or storage failure can never be
 * reclassified.
 */
internal suspend fun readSseBody(
    response: Response,
    limits: SseLimits,
    closedLocally: () -> Boolean = { false },
    onEvent: suspend (SseEvent) -> Unit,
): SseEnd {
    val decoder = SseDecoder(limits)
    val input = response.body?.byteStream() ?: return decoder.finish()
    val buffer = ByteArray(8192)
    while (true) {
        val count = readSseBytes(input, buffer, closedLocally) ?: return SseEnd.TRUNCATED
        if (count == -1) return decoder.finish()
        if (deliverSseBytes(decoder, buffer, count, limits, onEvent)) return SseEnd.COMPLETE
    }
}

/** A peer disconnect during the body read returns null; every other failure keeps its own code. */
private suspend fun readSseBytes(input: InputStream, buffer: ByteArray, closedLocally: () -> Boolean): Int? = try {
    input.readCancellable(buffer)
} catch (failure: NetworkException) {
    currentCoroutineContext().ensureActive()
    if (failure.error == NetworkError.CONNECTION && !closedLocally()) null else throw failure
}

/** Delivers each completed frame immediately; returns true when the protocol stop marker arrived. */
private suspend fun deliverSseBytes(
    decoder: SseDecoder,
    buffer: ByteArray,
    count: Int,
    limits: SseLimits,
    onEvent: suspend (SseEvent) -> Unit,
): Boolean {
    for (index in 0 until count) {
        val event = decoder.consumeByte(buffer[index].toInt() and 0xff) ?: continue
        currentCoroutineContext().ensureActive()
        onEvent(event)
        if (limits.stopAfterEvent?.invoke(event) == true) return true
    }
    return false
}

private suspend fun InputStream.readCancellable(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
    try {
        val count = read(buffer)
        currentCoroutineContext().ensureActive()
        count
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        throw NetworkException(NetworkError.CONNECTION)
    }
}
