package com.deepstudent.features.chat.backend.context

/**
 * chat_v2/context.rs — injected-context assembly, frozen desktop
 * host/plugins/chat-pipeline/src/context.ts. The current user message carries
 * `<user_query>` first, followed by `<injected_context>` with runtime facts,
 * ordered attachment/resource blocks and the turn-volatile prompt blocks.
 *
 * Runtime facts, attachment formatting and volatile blocks arrive as caller
 * inputs: this unit freezes assembly and ordering, not business fact sources
 * (S3.13+ attach the real providers; none are wired into assembly here).
 */
object InjectedContext {

    /** prompt-builder.ts escapeXmlContent: only & < > become entities. */
    fun escapeXmlContent(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    /** compaction-prompts.ts escapeUntrustedPromptData: fullwidth replacement. */
    fun escapeUntrustedPromptData(text: String): String = text
        .replace("&", "＆")
        .replace("<", "＜")
        .replace(">", "＞")

    /** context.ts buildUserQueryBlock — empty content yields no wrapper. */
    fun buildUserQueryBlock(userContent: String): String? {
        if (userContent.isEmpty()) return null
        return "<user_query>\n${escapeXmlContent(userContent)}\n</user_query>"
    }

    /**
     * `<user_query>` then `<injected_context>`, separated by a blank line. An
     * empty or null injected context leaves the wrapper out entirely.
     */
    fun wrapUserMessageText(userContent: String, injectedContext: String? = null): String {
        var combinedText = ""
        val userQuery = buildUserQueryBlock(userContent)
        if (userQuery != null) combinedText = userQuery
        if (!injectedContext.isNullOrEmpty()) {
            if (combinedText.isNotEmpty()) combinedText += "\n\n"
            combinedText += "<injected_context>\n$injectedContext\n</injected_context>"
        }
        return combinedText
    }

    /**
     * Block order: runtime facts → attachment/resource blocks in reference
     * order → turn-volatile text. Volatile blocks are pre-escaped XML fragments
     * and are appended verbatim, exactly like runtime facts.
     */
    fun buildInjectedContextBlocks(runtimeFacts: String, refs: List<FormattedBlock>, turnVolatile: String? = null): List<FormattedBlock> {
        val blocks = mutableListOf<FormattedBlock>()
        blocks.add(FormattedBlock.Text(runtimeFacts))
        for (ref in refs) blocks.add(ref)
        if (!turnVolatile.isNullOrEmpty()) blocks.add(FormattedBlock.Text(turnVolatile))
        return blocks
    }

    /** Text blocks joined by a blank line; image blocks yield their base64 payload. */
    fun collectInjectedContextTextAndImages(blocks: List<FormattedBlock>): Pair<String, List<String>> {
        var text = ""
        val images = mutableListOf<String>()
        for (block in blocks) {
            when (block) {
                is FormattedBlock.Text -> {
                    if (text.isNotEmpty()) text += "\n\n"
                    text += block.text
                }

                is FormattedBlock.Image -> images.add(block.base64)
            }
        }
        return text to images
    }

    /** Full composition for the current user message (combineUserContent). */
    fun combineUserContent(
        userContent: String,
        runtimeFacts: String,
        refs: List<FormattedBlock>,
        turnVolatile: String? = null,
    ): CombinedContent {
        val blocks = buildInjectedContextBlocks(runtimeFacts, refs, turnVolatile)
        val (text, images) = collectInjectedContextTextAndImages(blocks)
        return CombinedContent(wrapUserMessageText(userContent, text), images)
    }

    /** Context block with resource identity (desktop SendContextRef.formattedBlocks). */
    sealed interface FormattedBlock {
        data class Text(val text: String) : FormattedBlock
        data class Image(val mediaType: String, val base64: String) : FormattedBlock
    }

    data class CombinedContent(val text: String, val images: List<String>)
}
