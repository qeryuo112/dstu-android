package com.deepstudent.features.chat.backend.application.tools

import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderStreamEvent

/** Host admission and publication. Rejections are terminal, not provider failures. */
class ToolLoopRoundHooks(
    val beforeRequest: suspend (List<ProviderMessage>) -> Unit = {},
    val beforeToolBatch: suspend (Int) -> Unit = {},
    val publishToolBatch: suspend (Int, List<ToolRoundResult>) -> Unit = { _, _ -> },
)

/**
 * Event sink for one model request. It feeds the round collector and remembers the first fatal
 * collector code: a provider adapter may rewrite the callback exception (for example as NETWORK),
 * so the loop keeps the collector's stable code instead of the adapter's.
 */
internal class RoundEventIntake(val collector: ToolModelRoundCollector) : ProviderEventSink {
    var failure: ToolModelRoundException? = null
        private set

    override suspend fun emit(event: ProviderStreamEvent) {
        try {
            collector.accept(event)
        } catch (failure: ToolModelRoundException) {
            if (this.failure == null) this.failure = failure
            throw failure
        }
    }
}

internal fun ToolModelRoundException.toLoopFailure(): ToolLoopFailure = when (code) {
    ToolModelRoundFailure.INVALID_TOOL_STREAM -> ToolLoopFailure.INVALID_TOOL_STREAM
    ToolModelRoundFailure.DUPLICATE_CALL_ID -> ToolLoopFailure.DUPLICATE_CALL_ID
    ToolModelRoundFailure.TOOL_IDENTITY_CONFLICT -> ToolLoopFailure.TOOL_IDENTITY_CONFLICT
}
