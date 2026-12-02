package com.deepstudent.features.chat.backend.context

object ChatStablePrompt {
    val default: String by lazy {
        checkNotNull(ChatStablePrompt::class.java.getResourceAsStream("/chat/s312-stable-system.txt")).use {
            it.readBytes().decodeToString()
        }
    }

    fun withProjectInstructions(instructions: String?): String {
        if (instructions == null) return default
        val citationStart = default.indexOf("<citation_rules>")
        check(citationStart >= 0) { "stable citation rules are missing" }
        val text = InjectedContext.escapeXmlContent(instructions)
        val block = "<project_agents_instructions>\n$text\n</project_agents_instructions>\n\n"
        return default.replaceRange(citationStart, citationStart, block)
    }
}
