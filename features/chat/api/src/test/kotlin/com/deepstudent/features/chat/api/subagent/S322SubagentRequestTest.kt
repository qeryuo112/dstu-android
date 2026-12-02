package com.deepstudent.features.chat.api.subagent

import org.junit.Assert.assertThrows
import org.junit.Test

class S322SubagentRequestTest {
    @Test fun invalidInputIsRejectedBeforeItCanBeAdmitted() {
        val quota = SubagentQuota(1uL, 0, 100)
        assertThrows(IllegalArgumentException::class.java) { SubagentRequest("bad key", SubagentTask.ANSWER_A, "fixture", quota) }
        assertThrows(IllegalArgumentException::class.java) { SubagentRequest("key", SubagentTask.ANSWER_A, "x".repeat(4001), quota) }
        assertThrows(IllegalArgumentException::class.java) { SubagentQuota(1uL, -1, 100) }
        assertThrows(IllegalArgumentException::class.java) { SubagentQuota(1uL, 0, Long.MIN_VALUE) }
    }
}
