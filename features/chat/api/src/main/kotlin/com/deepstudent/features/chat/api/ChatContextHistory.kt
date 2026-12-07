package com.deepstudent.features.chat.api

/** A SQL capture owns the projection, revision and session policy from one snapshot. */
data class ChatContextHistory(
    val turn: TurnSnapshot,
    val compaction: ActiveChatCompaction?,
    val revision: String? = null,
    val memoryEnabled: Boolean = true,
)

data class ActiveChatCompaction(
    val id: String,
    val summaryMessageId: String,
    val tailStartMessageId: String,
    val rangeEndMessageId: String?,
)

fun interface ChatContextHistoryReader {
    suspend fun capture(sessionId: String): ChatContextHistory?
}
