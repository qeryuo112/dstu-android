package com.deepstudent.app.runtime.goal

import com.deepstudent.app.sync.MainIncomingDomains
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.features.chat.data.goal.SqlChatGoalStore
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.sync.data.apply.RegisteredIncomingRows
import com.deepstudent.services.sync.data.apply.RegisteredSqlRowApplier
import com.deepstudent.services.sync.data.capture.SyncCaptureRegistry
import com.deepstudent.services.sync.data.capture.SyncCategory
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class S323GoalSyncTest {
    private val root = Files.createTempDirectory("s323-sync").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val now = Instant.parse("2026-12-03T00:00:00Z")

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun textArrivesThroughRegisteredIncomingPortButLocalGoalNeverCapturesAppliesOrStartsOnB() = runBlocking {
        val registry = SyncCaptureRegistry.load(migrations)
        val goalEntry = registry.find(SharedDatabase.CHAT_V2, "chat_v2_goals")!!
        assertEquals(SyncCategory.LocalRuntime, goalEntry.category)
        assertEquals("NoConflict", goalEntry.conflictPolicy)
        assertFalse(registry.rowSyncKeys(SharedDatabase.CHAT_V2).containsKey("chat_v2_goals"))
        val registration = RegisteredIncomingRows(SharedDatabase.CHAT_V2, registry, MainIncomingDomains.chat)
        val applier = RegisteredSqlRowApplier(registration)
        DatabaseFactory.openShared(root.resolve("a.db"), SharedDatabase.CHAT_V2, migrations).use { a ->
            SqlChatRepository(a).save(
                ChatConversation(
                    ChatSession(S323_SESSION, "chat", now.toString(), now.toString()),
                    listOf(
                        ChatMessage("msg_user", S323_SESSION, "user", listOf("blk_user"), 1),
                        ChatMessage("msg_assistant", S323_SESSION, "assistant", listOf("blk_answer"), 2),
                    ),
                    listOf(
                        ChatBlock("blk_user", "msg_user", "content", "success", 0, BlockDetails(content = "真实用户请求")),
                        ChatBlock("blk_answer", "msg_assistant", "content", "success", 0, BlockDetails(content = "可同步的中文助手正文")),
                    ),
                ),
            )
            val manifest = com.deepstudent.services.sync.data.transfer.DatabaseManifestScope(
                "chat_v2",
                a,
                registry.rowSyncKeys(SharedDatabase.CHAT_V2),
            )
            val beforeGoal = manifest.snapshot()["checksum"]
            SqlChatGoalStore { a }.create(S323_SESSION, "仅本机目标", 9007199254740993L, now)
            assertEquals(beforeGoal, manifest.snapshot()["checksum"])
            assertEquals(0L, a.query("SELECT count(*) FROM __change_log WHERE table_name='chat_v2_goals'") { it.long(0) }.single())
            val rows = listOf("chat_v2_sessions", "chat_v2_messages", "chat_v2_blocks").flatMap { exportRows(a, it) }
            applier.validate(rows)
            val forbidden = exportRows(a, "chat_v2_goals", "session_id").single()
            assertTrue(runCatching { registration.validate(listOf(forbidden)) }.isFailure)
            withS323GoalRuntime(root.resolve("b"), emptyList()) { b, _ ->
                b.chat.transaction { applier.apply(this, rows) }
                val received = SqlChatRepository(b.chat).load(S323_SESSION)!!
                assertEquals("可同步的中文助手正文", received.blocks.single { it.id == "blk_answer" }.details.content)
                assertNull(b.goals.get(S323_SESSION))
                assertEquals(0L, b.chat.query("SELECT count(*) FROM chat_v2_goals") { it.long(0) }.single())
                assertTrue(runCatching { b.chat.transaction { applier.apply(this, listOf(forbidden)) } }.isFailure)
                assertNull(b.goals.get(S323_SESSION))
                b.drain()
                assertEquals(0, b.network.requests)
            }
        }
    }

    private fun exportRows(db: SqlDatabase, table: String, key: String = "id"): List<ByteArray> {
        val columns = db.query("SELECT name FROM pragma_table_info('$table') ORDER BY cid") { it.text(0) }
        val names = columns.joinToString(",") { "\"$it\"" }
        val types = columns.joinToString(",") { "typeof(\"$it\")" }
        return db.query("SELECT $names,$types FROM $table") { row ->
            val data = JsonValue.Object.from(
                columns.mapIndexed { i, name ->
                    name to when (row.text(i + columns.size)) {
                        "null" -> JsonValue.Null
                        "integer" -> JsonValue.integer(row.long(i))
                        "real" -> JsonValue.Number.raw(row.double(i).toString())
                        "text" -> JsonValue.text(row.text(i))
                        else -> error("unexpected fixture value")
                    }
                }.toMap(),
            )
            JsonValue.Object.Builder().put("database_name", "chat_v2").put("table_name", table)
                .put("record_id", (data[key] as JsonValue.Text).value).put("operation", "INSERT")
                .put("changed_at", now.toString()).put("data", data).put("source_device_id", "synthetic-a").put("source_seq", 1L)
                .build().literal().toByteArray()
        }
    }
}
