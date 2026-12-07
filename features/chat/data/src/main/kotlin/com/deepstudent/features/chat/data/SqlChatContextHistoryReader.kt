package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatContextHistoryReader
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlReadOperations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class SqlChatContextHistoryReader(private val database: () -> SqlDatabase) : ChatContextHistoryReader {
    override suspend fun capture(sessionId: String): ChatContextHistory? = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        active.ensureActive()
        val captured = database().readSnapshot { readChatContextHistory(sessionId) }
        active.ensureActive()
        captured
    }
}

internal fun SqlReadOperations.readChatContextHistory(sessionId: String): ChatContextHistory? {
    val conversation = readChat(sessionId) ?: return null
    val memoryEnabled = query(
        "SELECT COALESCE(memory_enabled,1) FROM chat_v2_session_state WHERE session_id=?",
        listOf(text(sessionId)),
    ) { it.long(0) != 0L }.singleOrNull() ?: true
    return ChatContextHistory(
        TurnSnapshot.freeze(conversation),
        activeChatCompaction(conversation.session),
        chatHistoryRevision(sessionId),
        memoryEnabled,
    )
}
