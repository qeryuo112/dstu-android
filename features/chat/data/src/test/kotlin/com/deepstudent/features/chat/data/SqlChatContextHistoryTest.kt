package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.api.ActiveChatCompaction
import com.deepstudent.features.chat.api.ChatContextHistoryReader
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SqlChatContextHistoryTest {
    private val root = Files.createTempDirectory("s312-context-history").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val local = "sess_s312_local"
    private val other = "sess_s312_other"

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun explicitCompactionPointerMustBelongToThisSessionAfterReopen(): Unit = runBlocking {
        open().use { db ->
            db.transaction {
                putSession(session(local))
                putSession(session(other))
            }
            db.compaction("first", local, 1)
            db.compaction("unselected_latest", local, 2)
            db.compaction("foreign", other, 3)
            db.pointer("first")
        }
        open().use { db ->
            val reader: ChatContextHistoryReader = SqlChatContextHistoryReader({ db })
            val expected = ActiveChatCompaction("first", "msg_summary_first", "msg_tail", "msg_end")
            assertEquals(expected, reader.capture(local)?.compaction)
            assertEquals(local, reader.capture(local)?.turn?.conversation?.session?.id)
            db.pointer("foreign")
            assertNull(reader.capture(local)?.compaction)
            db.pointer("missing")
            assertNull(reader.capture(local)?.compaction)
        }
    }

    @Test fun explicitNullDoesNotActivateACompactionButLegacyEmptyPointerPicksLatestLiveOne(): Unit = runBlocking {
        open().use { db ->
            db.transaction { putSession(session(local)) }
            db.compaction("first", local, 1)
            db.compaction("second", local, 2)
            db.compaction("deleted", local, 3)
            db.execute("UPDATE chat_v2_compactions SET deleted_at='2026-11-30T00:00:00Z' WHERE id='deleted'")
            val reader: ChatContextHistoryReader = SqlChatContextHistoryReader({ db })
            assertNull(reader.capture(local)?.compaction)
            db.pointer("")
            assertEquals("second", reader.capture(local)?.compaction?.id)
            assertNull(reader.capture("sess_absent"))
        }
    }

    private fun open() = DatabaseFactory.openShared(File(root, "chat_v2.db"), SharedDatabase.CHAT_V2, migrations)

    private fun session(id: String) = ChatSession(id, "general_chat", "2026-11-29T00:00:00Z", "2026-11-29T00:00:00Z")

    private fun SqlDatabase.compaction(id: String, session: String, time: Long) {
        execute(
            """INSERT INTO chat_v2_compactions(id,session_id,summary_message_id,tail_start_message_id,range_end_message_id,
               tail_start_time_created,created_at) VALUES(?,?,?,?,?,?,?)""",
            listOf(id, session, "msg_summary_$id", "msg_tail", "msg_end").map(SqlValue::Text) + List(2) { SqlValue.Integer(time) },
        )
    }

    private fun SqlDatabase.pointer(id: String) = execute(
        "UPDATE chat_v2_sessions SET last_compaction_id=? WHERE id=?",
        listOf(id, local).map(SqlValue::Text),
    )
}
