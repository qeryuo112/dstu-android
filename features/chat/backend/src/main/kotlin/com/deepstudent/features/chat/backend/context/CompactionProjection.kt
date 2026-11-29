package com.deepstudent.features.chat.backend.context

/**
 * compactionView (history-loader.ts): project the summary row and the tail
 * slice, or fall back safely to the raw ids when boundaries are missing or
 * the summary is empty.
 */
object CompactionProjection {

    data class CompactionView(val summary: LegacyChatMessage?, val ids: List<String>)

    data class CompactionRecord(
        val id: String,
        val summaryMessageId: String,
        val summaryText: String?,
        val tailStartMessageId: String,
        val rangeEndMessageId: String?,
    )

    fun view(record: CompactionRecord?, summaryBlockText: (messageId: String) -> String?, ids: List<String>): CompactionView {
        record ?: return CompactionView(null, ids)
        val summary = summaryBlockText(record.summaryMessageId)?.takeIf { it.isNotBlank() }
            ?: return CompactionView(null, ids)
        val tailIds = tailIds(record, ids) ?: return CompactionView(null, ids)
        return CompactionView(makeSummaryMessage(summary, record.id), tailIds)
    }

    /** summaryOnly keeps rows from rangeEnd; otherwise rows after tailStart. */
    private fun tailIds(record: CompactionRecord, ids: List<String>): List<String>? {
        val summaryOnly = record.tailStartMessageId == record.summaryMessageId
        val boundary = if (summaryOnly) record.rangeEndMessageId.orEmpty() else record.tailStartMessageId
        val index = ids.indexOf(boundary)
        if (index < 0) return null
        return ids.drop(index + if (summaryOnly) 1 else 0)
    }

    /** compaction-prompts.ts makeSummarySystemMessage over a caller-frozen summary. */
    fun makeSummaryMessage(summaryText: String, compactionId: String): LegacyChatMessage {
        val safeSummary = InjectedContext.escapeUntrustedPromptData(summaryText.trim())
        return makeEmptyMessage(
            "user",
            "<compacted_context>\n以下是对更早对话的锚定摘要。原始消息对 LLM 不可见但仍存在于数据库，用户可在 UI 中展开。\n\n${safeSummary}\n</compacted_context>",
        ).copy(
            metadata = MessageMetadata(
                kind = Microcompact.COMPACTION_SUMMARY_METADATA_KIND,
                hidden = false,
                extra = mapOf("compactionId" to compactionId),
            ),
        )
    }
}
