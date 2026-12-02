package com.deepstudent.app.runtime.subagent

import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentTask
import com.deepstudent.platform.network.NetworkPhase
import com.deepstudent.services.providers.api.ProviderException
import com.deepstudent.services.providers.api.ProviderFailureCode
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeoutException

class S322SubagentModelWorkerTest {
    @Test fun oneBoundTextRequestReturnsUsageWithoutToolsOrParentHistory(): Unit = runBlocking {
        val frames = listOf(
            """{"choices":[{"index":0,"delta":{"content":"结论："}}]}""",
            """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":1,"total_tokens":11}}""",
            """{"choices":[{"index":0,"delta":{"content":"𠮷字可用"}}]}""",
            s322Finish("stop"),
            S322_USAGE_FRAME,
            "[DONE]",
        )
        withS322ModelWorker(ProviderReplayReply.sse(frames)) {
            val work = s322ModelWork()
            assertEquals("结论：𠮷字可用", worker.run(work))
            assertEquals(1, requests)
            val captured = peer.captured()
            assertEquals("POST", captured.method)
            assertEquals(S322_PATH, captured.path)
            assertEquals("Bearer $S322_TEST_KEY", captured.headers["authorization"])
            val body = JsonValue.parseObject(captured.body)
            assertEquals(JsonValue.text(S322_MODEL), body["model"])
            assertEquals(JsonValue.Number.raw("0.4"), body["temperature"])
            assertEquals(JsonValue.Number.raw("0.6"), body["top_p"])
            val system = "Summarize only the supplied task. Return concise plain text. You have no tools or external resources."
            assertEquals(JsonValue.array(listOf(s322Message("system", system), s322Message("user", S322_DESCRIPTION))), body["messages"])
            for (forbidden in listOf("tools", "tool_choice", "exec", "image_url", "parent_note", "max_completion_tokens")) {
                assertFalse("sent $forbidden to the provider", body.containsKey(forbidden))
            }
            assertFalse(S322_TEST_KEY in captured.body)
            val limit = checkNotNull((body["max_tokens"] as? JsonValue.Number)?.asLongOrNull())
            assertEquals(1, usage.size)
            val report = usage.single()
            assertEquals(work.run.runId, report.runId)
            assertEquals(work.run.taskId, report.childTaskId)
            assertEquals(S322_REPORTED_USAGE, report.reported)
            assertTrue("input estimate must include framing", report.estimatedInputTokens > system.length + S322_DESCRIPTION.length)
            assertTrue("output is not estimated separately", report.estimatedOutputTokens > 0L)
            assertTrue("request exceeds the trusted quota", limit > 0L && limit + report.estimatedInputTokens <= work.quota.tokens.toLong())
        }
    }

    @Test fun budgetStaleDepthAndToolDeclarationsAreRejected(): Unit = runBlocking {
        withS322ModelWorker(ProviderReplayReply.sse(listOf("[DONE]"))) {
            val work = s322ModelWork()
            val denied = listOf(
                work.copy(quota = work.quota.copy(tokens = 1uL)),
                work.copy(depth = 0),
                work.copy(depth = SubagentLimits.MAX_DEPTH + 1),
                work.copy(quota = work.quota.copy(toolCalls = 1)),
                work.copy(kind = SubagentTask.ANSWER_A),
            )
            for (invalid in denied) {
                val failure = runCatching { worker.run(invalid) }.exceptionOrNull()
                assertTrue("invalid work was not rejected before the call", failure is IllegalArgumentException)
            }
            assertEquals(0, requests)
            assertTrue(usage.isEmpty())
        }
        val tool = """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_s322","type":"function",""" +
            """"function":{"name":"fixture_only","arguments":"{}"}}]}}]}"""
        assertRejectedStream(listOf(tool, s322Finish("tool_calls"), "[DONE]"), ProviderFailureCode.PROVIDER_ERROR)
        assertRejectedStream(listOf(s322Finish("length"), "[DONE]"), ProviderFailureCode.PROVIDER_ERROR)
        assertRejectedStream(emptyList(), ProviderFailureCode.STREAM_TRUNCATED)
    }

    @Test fun cancelWhileWaitingForProviderNeverReturnsResult(): Unit = runBlocking {
        withS322ModelWorker(ProviderReplayReply.sse(listOf(S322_USAGE_FRAME), keepOpen = true)) {
            var result: String? = null
            val call = launch { result = worker.run(s322ModelWork()) }
            try {
                try {
                    peer.captured()
                } catch (missing: TimeoutException) {
                    throw AssertionError("No provider request arrived before cancellation", missing)
                }
                withTimeout(2_000) { call.cancelAndJoin() }
                assertTrue("provider socket remained open after job cancellation", peer.disconnected())
                assertTrue(call.isCancelled)
                assertNull(result)
                assertEquals(1, requests)
                assertEquals(listOf(NetworkPhase.STARTED, NetworkPhase.CANCELLED), phases.toList())
                assertTrue("usage was sent more than once", usage.size <= 1)
                usage.singleOrNull()?.let { assertEquals(S322_REPORTED_USAGE, it.reported) }
            } finally {
                call.cancelAndJoin()
            }
        }
    }

    private suspend fun assertRejectedStream(terminal: List<String>, expected: ProviderFailureCode) {
        val partial = """{"choices":[{"index":0,"delta":{"content":"partial"}}]}"""
        withS322ModelWorker(ProviderReplayReply.sse(listOf(partial, S322_USAGE_FRAME) + terminal)) {
            val failure = runCatching { worker.run(s322ModelWork()) }.exceptionOrNull() as? ProviderException
            assertEquals("stream without a valid text completion", expected, failure?.failure?.code)
            assertEquals(1, requests)
            assertEquals(S322_REPORTED_USAGE, usage.single().reported)
        }
    }
}

private fun s322Message(role: String, text: String) = JsonValue.obj("role" to JsonValue.text(role), "content" to JsonValue.text(text))
