package com.deepstudent.services.providers.data

import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.platform.network.NetworkRequest
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.platform.network.ResponseHead
import com.deepstudent.platform.network.SseEnd
import com.deepstudent.platform.network.SseEvent
import com.deepstudent.platform.network.SseLimits

/** One replay ledger per provider response. Ordinary HTTP and the shared SSE framer are unchanged. */
class ProviderReplayTransport(private val network: NetworkTransport, private val logger: Logger = NoopLogger) :
    NetworkTransport by network {
    override suspend fun streamSse(
        request: NetworkRequest,
        limits: SseLimits,
        onResponse: suspend (ResponseHead) -> Unit,
        onEvent: suspend (SseEvent) -> Unit,
    ): SseEnd {
        val replay = ProviderFrameReplay(logger = logger)
        return network.streamSse(request, limits, onResponse) { frame ->
            if (replay.accept(frame.explicitEventId, frame.type, frame.data)) onEvent(frame)
        }
    }
}
