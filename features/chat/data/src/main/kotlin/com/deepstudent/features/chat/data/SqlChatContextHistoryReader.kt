package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.api.ActiveChatCompaction
import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatContextHistoryReader
import com.deepstudent.features.chat.api.SessionStorage
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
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
            val compaction = activeCompaction(conversation.session.id, conversation.session.storage)
            ChatContextHistory(TurnSnapshot.freeze(conversation), compaction)
        }
        active.ensureActive()
        captured
    }

    private fun SqlReadOperations.activeCompaction(sessionId: String, session: SessionStorage): ActiveChatCompaction? {
        val selectedId = session.lastCompactionId ?: return null
        return if (selectedId.isEmpty()) {
            query("$LIVE_COMPACTIONS ORDER BY created_at DESC LIMIT 1", listOf(text(sessionId)), ::row).singleOrNull()
        } else {
            query("$LIVE_COMPACTIONS AND id=?", listOf(text(sessionId), text(selectedId)), ::row).singleOrNull()
        }
    }

    private fun row(value: SqlRow) = ActiveChatCompaction(
        value.text(0),
        value.text(1),
        value.text(2),
        if (value.isNull(3)) null else value.text(3),
    )

    private companion object {
        const val LIVE_COMPACTIONS = """SELECT id, summary_message_id, tail_start_message_id, range_end_message_id
                                         FROM chat_v2_compactions WHERE session_id=? AND deleted_at IS NULL"""
    }
}
