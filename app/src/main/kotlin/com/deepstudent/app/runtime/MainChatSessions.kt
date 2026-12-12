package com.deepstudent.app.runtime

import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.features.chat.api.ChatSessionListPort
import com.deepstudent.features.chat.data.SqlChatSessionList
import com.deepstudent.platform.database.SqlDatabase

/** App wiring for the narrow read-only chat session list port. */
internal object MainChatSessions {
    fun create(database: () -> SqlDatabase): ChatSessionListPort = SqlChatSessionList(database, AndroidOperationLogger)
}
