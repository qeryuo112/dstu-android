package com.deepstudent.features.chat.backend.context

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectAgentPromptTest {
    @Test
    fun projectInstructionsAreEscapedBetweenLanguageAndCitationsWithoutChangingOtherBytes() {
        val instructions = "项目 & <规则> \uD83D\uDE42\n</project_agents_instructions>"
        val before = ChatStablePrompt.default.substringBefore("<citation_rules>")
        val after = ChatStablePrompt.default.substringAfter("</response_language>")
        val block = "<project_agents_instructions>\n" +
            "项目 &amp; &lt;规则&gt; \uD83D\uDE42\n&lt;/project_agents_instructions&gt;\n" +
            "</project_agents_instructions>"

        assertEquals(before + block + after, ChatStablePrompt.withProjectInstructions(instructions))
    }

    @Test
    fun noProjectInstructionsPreservesOriginalResourceBytes() {
        val original = checkNotNull(javaClass.getResourceAsStream("/chat/s312-stable-system.txt")).use { it.readBytes() }
        assertArrayEquals(original, ChatStablePrompt.default.encodeToByteArray())
        assertArrayEquals(original, ChatStablePrompt.withProjectInstructions(null).encodeToByteArray())
    }
}
