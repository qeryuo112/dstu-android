package com.deepstudent.features.chat.api

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatRunBudgetPayloadTest {
    @Test fun preserveExplicitZeroAndWideIntegerInTheLocalTaskPayload() {
        val budget = ChatRunBudget(
            "sess_fixture",
            maxRounds = 0,
            maxCostMicrosUsd = 0,
            pricing = ChatTokenPricing(0, 7, cacheHitMicrosPerMillion = 1),
            treeLimits = ChatTreeLimits(maxTokens = ULong.MAX_VALUE),
        )
        val payload = ChatRunBudgetPayload.encode(budget).literal()
        assertEquals(budget, ChatRunBudgetPayload.decode(JsonValue.parseObject(payload)))
    }

    @Test fun absentLimitsStayAbsent() {
        val budget = ChatRunBudgetPayload.decode(JsonValue.parseObject("""{"rootId":"sess_fixture"}"""))
        assertEquals(ChatTreeLimits(), budget.treeLimits)
        assertNull(budget.maxRounds)
        assertNull(budget.maxCostMicrosUsd)
        assertNull(budget.pricing)
    }

    @Test fun rejectFractionalAndOutOfRangeTreeLimits() {
        for (invalid in listOf("1.0", "-1", "18446744073709551616")) {
            assertThrows(DstuException::class.java) {
                ChatRunBudgetPayload.decodeTreeLimits(
                    JsonValue.parseObject(
                        """{"maxToolCalls":200,"maxTokens":$invalid,"maxWallClockSecs":1800}""",
                    ),
                )
            }
        }
    }
}
