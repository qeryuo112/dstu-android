package com.deepstudent.features.chat.backend

import com.deepstudent.features.chat.backend.context.AndroidRuntimeFacts
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class AndroidRuntimeFactsTest {
    private val now = Instant.parse("2026-11-29T23:04:05Z")
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun freezeTimeSensitiveFactsWithLocalDayAndNoImplicitShellAuthority() {
        val facts = AndroidRuntimeFacts.freeze("What time is it right now?", now, zone)
        assertTrue("当前时间: 2026-11-30 07:04:05" in facts)
        assertTrue("时区: +08:00" in facts)
        assertTrue("platform: android" in facts)
        assertTrue("execution_supported: false" in facts)
        assertTrue("network_default: deny" in facts)
        assertFalse("What time" in facts)
    }

    @Test fun timeComplexityIsNotATimeSensitiveQuery() {
        val facts = AndroidRuntimeFacts.freeze("Explain time complexity today", now, zone)
        assertTrue("当前日期: 2026-11-30" in facts)
        assertFalse("07:04:05" in facts)
    }
}
