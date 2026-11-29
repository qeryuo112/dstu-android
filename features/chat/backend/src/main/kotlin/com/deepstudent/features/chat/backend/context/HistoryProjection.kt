package com.deepstudent.features.chat.backend.context

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatMessage

/**
 * history.rs::load_chat_history projection over the frozen TurnSnapshot —
 * frozen desktop host/plugins/chat-pipeline/src/history-loader.ts +
 * history-replay.ts, restricted to what S3.12 owns:
 *
 * - original history order is preserved; current user/assistant IDs are excluded;
 * - assistant tool blocks become ordered call/result pairs with their original
 *   IDs (replay metadata supplies callId/roundText/llmContent overrides);
 * - workspace injection rows restore before the last user row;
 * - replayed tool definitions may enter as caller input but are never executed.
 *
 * Tool args/output are opaque JsonValue wires (literal() rendering), never
 * re-serialized by hand. All value toStrings stay redacted. Complex steps are
 * split across [MessageRowProjector], [AttachmentViews],
 * [CanonicalContentDecoder] and [CompactionProjection].
 */
object HistoryProjection {

    fun projectMessage(
        message: ChatMessage,
        blocks: List<ChatBlock>,
        replay: ToolPairBuilder.ReplayMeta,
        existing: MutableList<LegacyChatMessage>,
    ) = MessageRowProjector.project(message, blocks, replay, existing)

    /**
     * compactionView (history-loader.ts): project the summary row and the tail
     * slice, or fall back safely to the raw ids when boundaries are missing or
     * the summary is empty.
     */
    fun compactionView(
        record: CompactionProjection.CompactionRecord?,
        summaryBlockText: (messageId: String) -> String?,
        ids: List<String>,
    ): CompactionProjection.CompactionView = CompactionProjection.view(record, summaryBlockText, ids)

    /** compaction-prompts.ts makeSummarySystemMessage over a caller-frozen summary. */
    fun makeSummaryMessage(summaryText: String, compactionId: String): LegacyChatMessage =
        CompactionProjection.makeSummaryMessage(summaryText, compactionId)

    /**
     * Decodes a persisted canonical array; any malformed entry rejects the
     * whole array (parseCanonicalContent wholesale-failure semantics).
     */
    fun decodeCanonicalContent(value: JsonValue): List<CanonicalContentPart>? = CanonicalContentDecoder.decode(value)
}
