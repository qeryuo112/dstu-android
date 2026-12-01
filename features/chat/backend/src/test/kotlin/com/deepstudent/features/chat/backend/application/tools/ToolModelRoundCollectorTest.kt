package com.deepstudent.features.chat.backend.application.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.providers.api.ProviderStopReason
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderStreamResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolModelRoundCollectorTest {
    @Test fun toolCallRoundFlattensAssembledDeclarationsAfterCompletion() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(ProviderStreamEvent.TextDelta("wait"))
        collector.accept(ProviderStreamEvent.ReasoningDelta("thinking"))
        collector.accept(toolDelta(0, "call-A", "builtin-script_add", "{\"a\":1"))
        collector.accept(toolDelta(0, null, null, ",\"b\":4}"))
        collector.accept(toolDelta(1, "call-B", "builtin-script_add", "{\"a\":999}"))
        collector.accept(toolDelta(1, "call-B", "builtin-script_add", "{\"a\":2,\"b\":5}", complete = true))
        collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
        val result = ProviderStreamResult("assistant text", stopReason = ProviderStopReason.TOOL_CALL)
        val output = collector.finish(result)

        assertEquals("wait", output.text)
        assertEquals("thinking", output.reasoning)
        assertSame(result, output.result)
        assertEquals(listOf("call-A", "call-B"), output.calls.map { it.callId })
        assertEquals(listOf("builtin-script_add", "builtin-script_add"), output.calls.map { it.name })
        assertEquals(JsonValue.parseObject("{\"a\":1,\"b\":4}"), output.calls[0].arguments)
        assertEquals(JsonValue.parseObject("{\"a\":2,\"b\":5}"), output.calls[1].arguments)
        assertFalse("payload text must stay out of diagnostics", output.toString().contains("wait"))
        assertFalse(output.toString().contains("builtin-script_add"))
        assertFalse(output.calls[0].toString().contains("a\":1"))
    }

    @Test fun lengthStopKeepsAssembledJsonOutOfExecutableCalls() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(toolDelta(0, "call-L", "builtin-script_add", "{\"a\":7}"))
        collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.LENGTH))
        val output = collector.finish(ProviderStreamResult("truncated", stopReason = ProviderStopReason.LENGTH))

        assertEquals("", output.text)
        assertNull(output.reasoning)
        assertTrue("a length stop never exposes executable declarations", output.calls.isEmpty())
    }

    @Test fun truncatedArgumentsWithKnownIdentityStayNullWithoutRawText() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(toolDelta(0, "call-T", "builtin-script_add", "{"))
        collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
        val output = collector.finish(ProviderStreamResult("", stopReason = ProviderStopReason.TOOL_CALL))

        assertEquals(1, output.calls.size)
        assertEquals("call-T", output.calls[0].callId)
        assertEquals("builtin-script_add", output.calls[0].name)
        assertNull(output.calls[0].arguments)
    }

    @Test fun duplicateCallIdsInOneBatchFailWithStableCode() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(toolDelta(0, "call-D", "builtin-script_add", "{\"a\":1}"))
        collector.accept(toolDelta(1, "call-D", "builtin-script_add", "{\"a\":2}"))
        collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))

        val failure = runCatching {
            collector.finish(ProviderStreamResult("", stopReason = ProviderStopReason.TOOL_CALL))
        }.exceptionOrNull()
        assertTrue(failure is ToolModelRoundException)
        assertEquals(ToolModelRoundFailure.DUPLICATE_CALL_ID, (failure as ToolModelRoundException).code)
    }

    @Test fun conflictingIdentityFailsWithoutEchoingPayload() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(toolDelta(0, "call-A", "builtin-script_add", "{\"a\":1}"))

        val failure = runCatching {
            collector.accept(toolDelta(0, "call-B", "builtin-script_add", "{\"a\":2}"))
        }.exceptionOrNull()
        assertTrue(failure is ToolModelRoundException)
        assertEquals(ToolModelRoundFailure.TOOL_IDENTITY_CONFLICT, (failure as ToolModelRoundException).code)
        assertFalse(failure.message.orEmpty().contains("a\":2"))

        val later = runCatching {
            collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
            collector.finish(ProviderStreamResult("", stopReason = ProviderStopReason.TOOL_CALL))
        }.exceptionOrNull()
        assertEquals(
            "the first fatal code is replayed for the rest of the collector's life",
            ToolModelRoundFailure.TOOL_IDENTITY_CONFLICT,
            (later as? ToolModelRoundException)?.code,
        )
    }

    @Test fun rejectingAFramePermanentlyPoisonsTheCollector() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(toolDelta(0, "call-A", "builtin-script_add", "{\"a\":1}", complete = true))
        val first = runCatching {
            collector.accept(toolDelta(1, "call-B", "builtin-script_add", "a".repeat(65_537)))
        }
        assertTrue(first.exceptionOrNull() is ToolModelRoundException)
        assertEquals(ToolModelRoundFailure.INVALID_TOOL_STREAM, (first.exceptionOrNull() as ToolModelRoundException).code)

        val completion = runCatching { collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL)) }
        assertEquals(
            "a caught fatal rejection must not let the caller resume with a completion",
            ToolModelRoundFailure.INVALID_TOOL_STREAM,
            (completion.exceptionOrNull() as? ToolModelRoundException)?.code,
        )
        val output = runCatching {
            collector.finish(ProviderStreamResult("", stopReason = ProviderStopReason.TOOL_CALL))
        }
        assertEquals(
            "finish after a fatal rejection hands out no declaration",
            ToolModelRoundFailure.INVALID_TOOL_STREAM,
            (output.exceptionOrNull() as? ToolModelRoundException)?.code,
        )
    }

    @Test fun fragmentAfterAssembledCallWithholdsTheOldArguments() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(toolDelta(0, "call-R", "builtin-script_add", "{\"a\":1}", complete = true))
        collector.accept(toolDelta(0, null, null, "{\"b\":2}"))
        collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
        val output = collector.finish(ProviderStreamResult("", stopReason = ProviderStopReason.TOOL_CALL))

        assertEquals(1, output.calls.size)
        assertNull("a rejected late fragment must not resurrect the old arguments", output.calls[0].arguments)
    }

    @Test fun completionStopReasonMustMatchTheFinishedResult() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))

        val failure = runCatching {
            collector.finish(ProviderStreamResult("", stopReason = ProviderStopReason.STOP))
        }.exceptionOrNull()
        assertTrue(failure is ToolModelRoundException)
        assertEquals(ToolModelRoundFailure.INVALID_TOOL_STREAM, (failure as ToolModelRoundException).code)
    }

    @Test fun eventsAfterCompletionAreRejected() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))

        val failure = runCatching { collector.accept(ProviderStreamEvent.TextDelta("late")) }.exceptionOrNull()
        assertTrue(failure is ToolModelRoundException)
        assertEquals(ToolModelRoundFailure.INVALID_TOOL_STREAM, (failure as ToolModelRoundException).code)
    }

    @Test fun finishRequiresACompletedStream() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        collector.accept(ProviderStreamEvent.TextDelta("partial"))

        val failure = runCatching {
            collector.finish(ProviderStreamResult("partial", stopReason = ProviderStopReason.STOP))
        }.exceptionOrNull()
        assertTrue(failure is ToolModelRoundException)
        assertEquals(ToolModelRoundFailure.INVALID_TOOL_STREAM, (failure as ToolModelRoundException).code)
    }

    @Test fun malformedDeclarationIdentityFailsWithoutEchoingIt() {
        val controlId = ToolModelRoundCollector("msg_s318", 1)
        assertEquals(
            ToolModelRoundFailure.INVALID_TOOL_STREAM,
            runCatching { controlId.accept(toolDelta(0, "call\u0001bad", "builtin-script_add", "{}")) }
                .exceptionOrNull()
                .let { (it as? ToolModelRoundException)?.code },
        )
        val oversized = ToolModelRoundCollector("msg_s318", 1)
        assertEquals(
            ToolModelRoundFailure.INVALID_TOOL_STREAM,
            runCatching { oversized.accept(toolDelta(0, "a".repeat(129), "builtin-script_add", "{}")) }
                .exceptionOrNull()
                .let { (it as? ToolModelRoundException)?.code },
        )
        val badName = ToolModelRoundCollector("msg_s318", 1)
        assertEquals(
            ToolModelRoundFailure.INVALID_TOOL_STREAM,
            runCatching { badName.accept(toolDelta(0, "call-N", "bad name", "{}")) }
                .exceptionOrNull()
                .let { (it as? ToolModelRoundException)?.code },
        )
    }

    @Test fun declarationsBeyondTheToolBudgetFailTheWholeBatch() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        val failure = runCatching {
            for (index in 0..128) {
                collector.accept(toolDelta(index, "call-$index", "builtin-script_add", "{}"))
            }
            collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
            collector.finish(ProviderStreamResult("", stopReason = ProviderStopReason.TOOL_CALL))
        }.exceptionOrNull()
        assertTrue("129 declarations must not surface the first 128 as executable", failure is ToolModelRoundException)
        assertEquals(ToolModelRoundFailure.INVALID_TOOL_STREAM, (failure as ToolModelRoundException).code)
    }

    @Test fun oneOversizedDeclarationFailsTheWholeBatchInsteadOfDroppingIt() {
        val collector = ToolModelRoundCollector("msg_s318", 1)
        val oversized = "a".repeat(65_537)
        val failure = runCatching {
            collector.accept(toolDelta(0, "call-A", "builtin-script_add", "{\"a\":1}", complete = true))
            collector.accept(toolDelta(1, "call-B", "builtin-script_add", oversized))
            collector.accept(ProviderStreamEvent.Completed(ProviderStopReason.TOOL_CALL))
            collector.finish(ProviderStreamResult("", stopReason = ProviderStopReason.TOOL_CALL))
        }.exceptionOrNull()
        assertTrue("an uncreatable oversized slot must not leave only the valid call", failure is ToolModelRoundException)
        assertEquals(ToolModelRoundFailure.INVALID_TOOL_STREAM, (failure as ToolModelRoundException).code)
    }

    private fun toolDelta(index: Int, id: String?, name: String?, arguments: String, complete: Boolean = false) =
        ProviderStreamEvent.ToolCallDelta(
            index = index,
            id = id,
            type = "function",
            name = name,
            argumentsFragment = arguments,
            argumentsComplete = complete,
        )
}
