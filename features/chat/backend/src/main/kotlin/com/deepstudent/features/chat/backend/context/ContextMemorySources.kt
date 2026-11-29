package com.deepstudent.features.chat.backend.context

object ContextMemorySources {
    fun format(sources: List<String>): String? {
        val items = mutableListOf<String>()
        var total = 0
        for (text in sources.take(MAX_ITEMS)) {
            val bounded = text.truncateCodePoints()
            val item = "[记忆-${items.size + 1}] ${InjectedContext.escapeXmlContent(bounded)}"
            val size = item.codePointCount(0, item.length)
            if (items.isNotEmpty() && total + size > MAX_TOTAL) break
            items.add(item)
            total += size
        }
        if (items.isEmpty()) return null
        return items.joinToString("\n", prefix = "<context>\n<memory>\n", postfix = "\n</memory>\n</context>")
    }

    private fun String.truncateCodePoints(): String = if (codePointCount(0, length) <= MAX_ITEM) {
        this
    } else {
        substring(0, offsetByCodePoints(0, MAX_ITEM)) + "…（已截断）"
    }

    private const val MAX_ITEMS = 3
    private const val MAX_ITEM = 1_500
    private const val MAX_TOTAL = 3_000
}
