package com.deepstudent.features.chat.backend

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnBlockKind
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.chat.api.ChatTurnRequest
import com.deepstudent.features.chat.backend.application.ChatUsageHeuristics
import org.junit.Assert.assertEquals
import org.junit.Test

/** Cross-checks the frozen desktop `estimate_tokens` weights (token-budget.ts) on the JVM. */
class ChatUsageHeuristicsTest {
    private fun request(prompt: String): ChatTurnRequest {
        val taskId = TaskId.parse("task_s311")
        return ChatTurnRequest(taskId, 1, ChatTurnContract.sessionId(taskId), "https://example.test/v1", prompt, "fixture-chat")
    }

    private fun blocks(vararg entries: Pair<ChatTurnBlockKind, String>): List<ChatTurnBlock> = entries.mapIndexed { index, (kind, text) ->
        ChatTurnBlock("blk_$index", kind, text)
    }

    @Test fun emptyTextEstimatesZeroForUnreportedEmptyTurn() {
        assertEquals(0L, ChatUsageHeuristics.estimateTokens(""))
    }

    @Test fun asciiWeightsUseQuarterAndFractionalAccumulation() {
        assertEquals(1L, ChatUsageHeuristics.estimateTokens("abc"))
        assertEquals(2L, ChatUsageHeuristics.estimateTokens("abc123"))
        assertEquals(1L, ChatUsageHeuristics.estimateTokens("a b"))
        assertEquals(1L, ChatUsageHeuristics.estimateTokens(":"))
    }

    @Test fun cjkKanaHangulAndOtherCodePointsFollowFrozenWeights() {
        assertEquals(4L, ChatUsageHeuristics.estimateTokens("本机请求"))
        assertEquals(1L, ChatUsageHeuristics.estimateTokens("あ"))
        assertEquals(1L, ChatUsageHeuristics.estimateTokens("한"))
        assertEquals(1L, ChatUsageHeuristics.estimateTokens("é"))
        assertEquals(5L, ChatUsageHeuristics.estimateTokens("user: 本机请求\n"))
    }

    @Test fun singleUserMessageAddsFourFramingTokens() {
        assertEquals(9L, ChatUsageHeuristics.estimateTurn(request("本机请求"), emptyList()).promptTokens)
        assertEquals(6L, ChatUsageHeuristics.estimateTurn(request("abc"), emptyList()).promptTokens)
    }

    @Test fun outputSumsVisibleTextAndThinkingEstimates() {
        val estimate = ChatUsageHeuristics.estimateTurn(
            request("本机请求"),
            blocks(
                ChatTurnBlockKind.THINKING to "恢复前思考",
                ChatTurnBlockKind.CONTENT to "第一段",
            ),
        )
        assertEquals(9L, estimate.promptTokens)
        assertEquals(3L + 5L, estimate.completionTokens)
    }

    @Test fun emptyTurnKeepsZeroOutput() {
        val estimate = ChatUsageHeuristics.estimateTurn(request("本机请求"), emptyList())
        assertEquals(0L, estimate.completionTokens)
    }
}
