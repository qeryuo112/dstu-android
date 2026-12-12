package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.ChatSessionIds
import com.deepstudent.features.chat.api.ChatSessionTitles
import com.deepstudent.features.chat.api.SessionDetails
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** S3.27 session list behaviour over the real frozen migration database. */
class S327ChatSessionListTest {
    private val root = Files.createTempDirectory("s327-sessions").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun listsOnlyActiveReadableSessionsInStableOrder() = runBlocking {
        open().use { db ->
            seed(db)
            val page = SqlChatSessionList({ db }).list(limit = 10)
            assertEquals(listOf("sess_b", "sess_a", "sess_c"), page.sessions.map { it.sessionId })
            assertEquals("标题 B", page.sessions.first().title)
            assertEquals("首条消息内容", page.sessions.single { it.sessionId == "sess_a" }.title)
            assertEquals(ChatSessionTitles.UNTITLED, page.sessions.single { it.sessionId == "sess_c" }.title)
            assertTrue(page.sessions.none { it.sessionId == "sess_tombstone" || it.sessionId == "sess_inactive" })
            assertTrue(page.sessions.none { !ChatSessionIds.isReadable(it.sessionId) })
        }
    }

    @Test fun pagesNeverRepeatASessionAndHistoryStaysReadable() = runBlocking {
        open().use { db ->
            seed(db)
            val port = SqlChatSessionList({ db })
            val first = port.list(limit = 2)
            val second = port.list(limit = 2, cursor = first.nextCursor)
            assertEquals(listOf("sess_b", "sess_a"), first.sessions.map { it.sessionId })
            assertEquals(listOf("sess_c"), second.sessions.map { it.sessionId })
            assertEquals(null, second.nextCursor)
            val history = checkNotNull(SqlChatConversationMutations({ db }).snapshot("sess_a"))
            assertEquals(listOf("msg_a_user", "msg_a_assistant"), history.conversation.messages.map { it.id })
        }
    }

    private fun open() = DatabaseFactory.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations)

    private suspend fun seed(db: SqlDatabase) {
        listOf(
            ChatSession("sess_a", "general_chat", "2026-12-01T00:00:00Z", "2026-12-01T00:00:00Z"),
            ChatSession("sess_b", "general_chat", "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z", details = SessionDetails(title = "标题 B")),
            ChatSession("sess_c", "general_chat", "2026-12-01T00:00:00Z", "2026-11-30T00:00:00Z"),
            ChatSession("sess_tombstone", "general_chat", "2026-12-01T00:00:00Z", "2026-12-03T00:00:00Z"),
            ChatSession("sess_inactive", "general_chat", "2026-12-01T00:00:00Z", "2026-12-04T00:00:00Z", persistStatus = "archived"),
            ChatSession("legacy-row", "general_chat", "2026-12-01T00:00:00Z", "2026-12-05T00:00:00Z"),
        ).forEach { session ->
            SqlChatRepository(db).save(ChatConversation(session, messages(session.id), blocks(session.id)))
        }
        db.execute("UPDATE chat_v2_sessions SET deleted_at='2026-12-03T00:00:00Z' WHERE id='sess_tombstone'")
    }

    private fun messages(sessionId: String): List<ChatMessage> = if (sessionId == "sess_a") {
        listOf(
            ChatMessage("msg_a_user", sessionId, "user", listOf("blk_a_user"), 1),
            ChatMessage("msg_a_assistant", sessionId, "assistant", listOf("blk_a_assistant"), 2),
        )
    } else {
        emptyList()
    }

    private fun blocks(sessionId: String): List<ChatBlock> = if (sessionId == "sess_a") {
        listOf(
            ChatBlock("blk_a_user", "msg_a_user", "content", "success", 0, BlockDetails(content = "首条消息内容")),
            ChatBlock("blk_a_assistant", "msg_a_assistant", "content", "success", 0, BlockDetails(content = "回答")),
        )
    } else {
        emptyList()
    }
}
