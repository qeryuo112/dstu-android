package com.deepstudent.features.chat.api

/** The selected compaction and ordered chat rows are captured under the same database snapshot. */
data class ChatContextHistory(val turn: TurnSnapshot, val compaction: ActiveChatCompaction?)

data class ActiveChatCompaction(
    val id: String,
    val summaryMessageId: String,
    val tailStartMessageId: String,
    val rangeEndMessageId: String?,
)

fun interface ChatContextHistoryReader {
    suspend fun capture(sessionId: String): ChatContextHistory?
}
