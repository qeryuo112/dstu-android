package com.deepstudent.features.chat.backend.context

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object AndroidRuntimeFacts {
    fun freeze(query: String, now: Instant, zone: ZoneId): String {
        val local = now.atZone(zone)
        val date = if (timeSensitive(query)) "当前时间: ${precise.format(local)}" else "当前日期: ${local.toLocalDate()}"
        val offset = local.offset.id.replace("Z", "+00:00")
        return """<runtime_facts>
            |$date
            |时区: $offset
            |os: android
            |platform: android
            |local_shell: none
            |shell_path: none
            |sandbox_backend: none
            |shell_kind: none
            |output_encoding: none
            |execution_supported: false
            |non_interactive: true
            |pty_available: false
            |persistent_shell_session: false
            |network_default: deny
            |</runtime_facts>
        """.trimMargin()
    }

    private fun timeSensitive(query: String): Boolean {
        val text = query.lowercase(Locale.ROOT)
        if (excluded.any(text::contains)) return false
        return direct.any(text::contains)
    }

    private val precise = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
    private val excluded = listOf("时间复杂度", "空间复杂度", "time complexity", "space complexity")
    private val direct = listOf(
        "当前时间", "现在几点", "现在几号", "现在是", "今天", "明天", "昨天", "后天", "今晚", "今早", "日期", "周几", "星期几", "时区",
        "本周", "下周", "本月", "今年", "明年", "截止", "到期", "过期", "current time", "what time", "right now", "current date", "today",
        "tomorrow", "yesterday", "timezone", "this week", "next week", "this month", "this year",
        "deadline", "due date", "expires", "expiration",
    )
}
