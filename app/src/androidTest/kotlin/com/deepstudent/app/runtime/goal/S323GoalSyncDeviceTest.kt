package com.deepstudent.app.runtime.goal

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.deepstudent.app.runtime.tools.s318Request
import com.deepstudent.app.sync.MainIncomingDomains
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.goal.ChatGoal
import com.deepstudent.features.chat.api.goal.ChatGoalStatus
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseRegistry
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.sync.data.apply.RegisteredIncomingRows
import com.deepstudent.services.sync.data.apply.RegisteredSqlRowApplier
import com.deepstudent.services.sync.data.capture.SyncCaptureRegistry
import com.deepstudent.services.sync.data.capture.SyncCategory
import com.deepstudent.services.sync.data.changelog.SqlPublicationSource
import com.deepstudent.services.sync.data.transfer.DatabaseManifestScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class S323GoalSyncDeviceTest {
    @Test fun publishesContentAndRejectsGoalOnSeparateAndroidDatabase() = runBlocking {
        withS323GoalDevice {
            val content = "合成助手正文：可同步的文本 ✓"
            val peer = peer(s323DeviceText(content))
            val model = s323DeviceModel("http://127.0.0.1:${peer.port}/v1")
            goals.create(sessionId, "synthetic local-only goal", 7L, model)
            val stopped = settled(ChatGoalStatus.BUDGET_LIMITED) { peer.requestCount }
            val turns = assertTerminalTurns(stopped, listOf(S323DeviceOutcome()))
            assertUsage(turns, 7)
            assertEquals(1, peer.requestCount)
            peer.s318Request(model) {}
            val conversation = history().conversation
            conversation.assertS323Content(listOf(S323_DEVICE_SEED), listOf(content))
            val assistant = conversation.messages.single { it.role == "assistant" }
            val answer = conversation.blocks.single { it.messageId == assistant.id && it.type == "content" }

            val migrations = BundledMigrationSource(app)
            val registry = SyncCaptureRegistry.load(migrations)
            val entry = checkNotNull(registry.find(SharedDatabase.CHAT_V2, GOAL_TABLE))
            assertEquals(SyncCategory.LocalRuntime, entry.category)
            assertEquals("NoConflict", entry.conflictPolicy)
            val keys = registry.rowSyncKeys(SharedDatabase.CHAT_V2)
            assertFalse(GOAL_TABLE in keys)
            val sourceManifest = DatabaseManifestScope(SharedDatabase.CHAT_V2.id, chat, keys)
            val before = sourceManifest.snapshot()
            assertTrue(before["checksum"] is JsonValue.Text)
            val local = currentGoal()
            val edit = "synthetic second local-only objective"
            val edited = goals.edit(sessionId, local.goalId, local.revision, edit, local.accounting.tokenBudget)
            assertEquals(local.goalId, edited.goalId)
            assertTrue("goal-only edit did not persist", currentGoal().objective == edit && edited.revision > local.revision)
            assertEquals("goal-only edit changed the chat database manifest", before, sourceManifest.snapshot())
            assertNoGoalChanges(chat)

            val publication = SqlPublicationSource(chat, SharedDatabase.CHAT_V2, keys).pending()
            val rows = publishedSession(publication, conversation, answer)
            val applier = RegisteredSqlRowApplier(RegisteredIncomingRows(SharedDatabase.CHAT_V2, registry, MainIncomingDomains.chat))
            applier.validate(rows)
            val root = Files.createTempDirectory(app.cacheDir.toPath(), "s323-sync-destination-").toFile()
            try {
                DatabaseRegistry.openShared(root.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, migrations).use { replica ->
                    replica.transaction { applier.apply(this, rows) }
                    assertReceived(replica, sessionId, answer)
                    assertNoGoals(replica)
                    val scope = DatabaseManifestScope(SharedDatabase.CHAT_V2.id, replica, keys)
                    val beforeReject = scope.snapshot()
                    val versions = rowVersions(replica)
                    val changes = replica.query("SELECT COUNT(*) FROM __change_log") { it.long(0) }.single()
                    val forbidden = rejectedGoalWireRow(edited)
                    assertThrows(IllegalArgumentException::class.java) {
                        replica.transaction { applier.apply(this, listOf(forbidden)) }
                    }
                    assertEquals(beforeReject, scope.snapshot())
                    assertEquals(versions, rowVersions(replica))
                    assertEquals(changes, replica.query("SELECT COUNT(*) FROM __change_log") { it.long(0) }.single())
                    assertNoGoals(replica)
                    assertReceived(replica, sessionId, answer)
                }
            } finally {
                check(root.deleteRecursively()) { "isolated destination cleanup failed" }
            }
        }
    }

    private fun publishedSession(publication: List<ByteArray>, conversation: ChatConversation, answer: ChatBlock): List<ByteArray> {
        val ids = mapOf(
            "chat_v2_sessions" to setOf(conversation.session.id),
            "chat_v2_messages" to conversation.messages.map { it.id }.toSet(),
            "chat_v2_blocks" to conversation.blocks.map { it.id }.toSet(),
        )
        val changes = publication.map { bytes -> bytes to JsonValue.parseObject(bytes.decodeToString(throwOnInvalidSequence = true)) }
        assertFalse("registered publication included a goal", changes.any { (_, row) -> row["table_name"] == JsonValue.text(GOAL_TABLE) })
        val rows = changes.filter { (_, row) ->
            val table = (row["table_name"] as? JsonValue.Text)?.value
            val id = (row["record_id"] as? JsonValue.Text)?.value
            table != null && id != null && ids[table]?.contains(id) == true
        }
        val recorded = rows.map { (_, row) -> row["table_name"] to row["record_id"] }.toSet()
        val expected = ids.flatMap { (table, keys) -> keys.map { JsonValue.text(table) to JsonValue.text(it) } }.toSet()
        assertEquals(expected, recorded)
        val answerId = JsonValue.text(answer.id)
        val answerText = JsonValue.text(checkNotNull(answer.details.content))
        assertTrue(
            "formal assistant content is missing from publication",
            rows.any { (_, row) -> row["record_id"] == answerId && (row["data"] as? JsonValue.Object)?.get("content") == answerText },
        )
        return rows.map { it.first }
    }

    private suspend fun assertReceived(replica: SqlDatabase, sessionId: String, source: ChatBlock) {
        val incoming = checkNotNull(SqlChatRepository(replica).load(sessionId)) { "destination session missing: $sessionId" }
        assertEquals(sessionId, incoming.session.id)
        val answer = incoming.blocks.single { it.id == source.id }
        assertEquals(source.messageId, answer.messageId)
        assertEquals("assistant", incoming.messages.single { it.id == answer.messageId }.role)
        val expected = checkNotNull(source.details.content).encodeToByteArray()
        val actual = checkNotNull(answer.details.content).encodeToByteArray()
        assertTrue("destination assistant UTF-8 differs for $sessionId", actual.contentEquals(expected))
    }

    private fun assertNoGoals(db: SqlDatabase) {
        assertEquals(0L, db.query("SELECT COUNT(*) FROM chat_v2_goals") { it.long(0) }.single())
        assertNoGoalChanges(db)
        assertFalse("forbidden goal left a destination row version", rowVersions(db).any { it.first() == GOAL_TABLE })
    }

    private fun assertNoGoalChanges(db: SqlDatabase) {
        assertEquals(0L, db.query("SELECT COUNT(*) FROM __change_log WHERE table_name='chat_v2_goals'") { it.long(0) }.single())
    }

    private fun rowVersions(db: SqlDatabase) = db.query(
        """SELECT table_name,record_id,changed_at,device,seq,deleted FROM __android_sync_row_versions
           ORDER BY table_name,record_id""",
    ) { listOf(it.text(0), it.text(1), it.text(2), it.text(3), it.long(4).toString(), it.long(5).toString()) }

    /** Only the negative row is constructed by the test; all admitted bytes come from the registered publisher. */
    private fun rejectedGoalWireRow(goal: ChatGoal): ByteArray {
        val accounting = goal.accounting
        val data = JsonValue.Object.Builder().put("session_id", goal.sessionId).put("goal_id", goal.goalId)
            .put("objective", goal.objective).put("status", goal.status.wire)
            .put("token_budget", accounting.tokenBudget?.let(JsonValue::integer) ?: JsonValue.Null)
            .put("tokens_used", accounting.tokensUsed).put("time_used_seconds", accounting.timeUsedSeconds)
            .put("continuation_count", accounting.continuationCount).put("created_at_ms", goal.createdAtMillis)
            .put("updated_at_ms", goal.revision).build()
        return JsonValue.Object.Builder().put("database_name", SharedDatabase.CHAT_V2.id).put("table_name", GOAL_TABLE)
            .put("record_id", goal.sessionId).put("operation", "Insert").put("changed_at", Instant.ofEpochMilli(goal.revision).toString())
            .put("data", data).put("source_device_id", "s323-synthetic-source").put("source_seq", 1L)
            .build().literal().encodeToByteArray()
    }

    private companion object {
        const val GOAL_TABLE = "chat_v2_goals"
    }
}
