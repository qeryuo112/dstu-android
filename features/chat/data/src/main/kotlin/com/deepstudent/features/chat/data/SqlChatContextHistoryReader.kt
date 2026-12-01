package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatContextHistoryReader
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class SqlChatContextHistoryReader(private val database: () -> SqlDatabase) : ChatContextHistoryReader {
    override suspend fun capture(sessionId: String): ChatContextHistory? = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        active.ensureActive()
        val captured = database().readSnapshot {
            val conversation = readChat(sessionId) ?: return@readSnapshot null
            ChatContextHistory(TurnSnapshot.freeze(conversation), activeChatCompaction(conversation.session))
        }
        active.ensureActive()
        captured
    }
}
