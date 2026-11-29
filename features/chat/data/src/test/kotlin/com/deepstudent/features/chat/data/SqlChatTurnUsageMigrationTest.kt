package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnBlockKind
import com.deepstudent.features.chat.api.ChatTurnContract
import com.deepstudent.features.chat.api.ChatTurnIds
import com.deepstudent.features.chat.api.ChatTurnRequest
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.api.ChatUsageAccounting
import com.deepstudent.features.chat.api.ChatUsageSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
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

/** Real SQLite contract for the private ledger v1→v2 migration and provenance-preserving replay. */
class SqlChatTurnUsageMigrationTest {
    private val root = Files.createTempDirectory("s311-chat-usage-migration-").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val source = MigrationSource { project.resolve(it).readBytes() }
    private val chatFile = File(root, "chat_v2.db")
    private val usageFile = File(root, "llm_usage.db")
    private val at = Instant.parse("2026-11-30T00:00:00Z")

    @After fun cleanup() {
        root.deleteRecursively()
    }

    private fun openChat(): SqlDatabase = DatabaseFactory.openShared(chatFile, SharedDatabase.CHAT_V2, source)
    private fun openUsage(): SqlDatabase = DatabaseFactory.openShared(usageFile, SharedDatabase.LLM_USAGE, source)

    @Test fun v1RowsKeepTheirMeaningAfterMigrationAndNewSourcesReplayStably() = runBlocking {
        writeV1LedgerWithOldRows()
        openChat().use { db ->
            SqlChatTurnStore(db)
            assertEquals(listOf(2L), db.query("SELECT version FROM __android_chat_turn_schema WHERE database='chat_turn'") { it.long(0) })

            val oldApi = checkNotNull(readChatTurnUsageCandidate(db, TaskId.parse("task_old_api"), 1))
            assertEquals(ChatTurnUsageCounts(11, 7, 18, null, null, null), oldApi.counts)
            assertEquals("api", oldApi.outcome.tokenSource)
            val oldPartial = checkNotNull(readChatTurnUsageCandidate(db, TaskId.parse("task_old_partial"), 1))
            assertEquals(11L, oldPartial.counts.promptTokens)
            assertNull(oldPartial.counts.completionTokens)
            assertEquals("api", oldPartial.outcome.tokenSource)

            openUsage().use { usageDb ->
                val reconciler = SqlChatTurnUsageReconciler({ db }, { usageDb })
                assertTrue(reconciler.reconcile(TaskId.parse("task_old_api"), 1))
                assertTrue(reconciler.reconcile(TaskId.parse("task_old_api"), 1))
                assertFalse(reconciler.reconcile(TaskId.parse("task_old_partial"), 1))
                assertEquals(
                    listOf("api" to 18L),
                    usageDb.query("SELECT token_source,total_tokens FROM llm_usage_logs") {
                        it.text(0) to
                            it.long(1)
                    },
                )
            }
        }

        openChat().use { db ->
            val store = SqlChatTurnStore(db)
            val heuristic = request("task_new_heuristic", 2)
            store.complete(heuristic, content(heuristic, "第一段"), labels(heuristic, ChatUsageSource.HEURISTIC, 9, 3), at)
            val mixed = request("task_new_mixed", 3)
            store.complete(mixed, content(mixed, "第一段"), labels(mixed, ChatUsageSource.MIXED, 11, 3), at)
            openUsage().use { usageDb ->
                val reconciler = SqlChatTurnUsageReconciler({ db }, { usageDb })
                assertTrue(reconciler.reconcile(heuristic.taskId, 2))
                assertTrue(reconciler.reconcile(heuristic.taskId, 2))
                assertTrue(reconciler.reconcile(mixed.taskId, 3))
                val rows = usageDb.query(
                    "SELECT token_source,status,prompt_tokens,completion_tokens,total_tokens FROM llm_usage_logs ORDER BY total_tokens",
                ) { listOf(it.text(0), it.text(1), it.long(2), it.long(3), it.long(4)) }
                assertEquals(
                    listOf(
                        listOf("heuristic", "success", 9L, 3L, 12L),
                        listOf("mixed", "success", 11L, 3L, 14L),
                        listOf("api", "success", 11L, 7L, 18L),
                    ),
                    rows,
                )
            }
        }
    }

    private fun request(task: String, generation: Long): ChatTurnRequest {
        val id = TaskId.parse(task)
        return ChatTurnRequest(id, generation, ChatTurnContract.sessionId(id), "https://example.test/v1", "本机请求", "fixture-chat")
    }

    private fun content(request: ChatTurnRequest, text: String) = listOf(
        ChatTurnBlock(ChatTurnIds.of(request.taskId, request.generation).blockId, ChatTurnBlockKind.CONTENT, text),
    )

    private fun labels(request: ChatTurnRequest, source: ChatUsageSource, prompt: Long, completion: Long) = ChatTurnUsage(
        metadata = ChatTurnUsageMetadata("custom", "fixture-chat", "chat.direct.model", "openai_chat_completions"),
        promptTokens = prompt,
        completionTokens = completion,
        totalTokens = prompt + completion,
        accounting = ChatUsageAccounting(source),
    )

    private fun writeV1LedgerWithOldRows() {
        openChat().use { db ->
            db.execute(V1_SCHEMA_TABLE)
            db.execute(V1_FACTS_TABLE)
            db.execute(V1_ACKS_TABLE)
            db.execute(V1_USAGE_TABLE)
            db.execute("INSERT INTO __android_chat_turn_schema VALUES('chat_turn',1)")
            insertV1Fact(db, "task_old_api", "success")
            insertV1Usage(db, "task_old_api", "success", prompt = 11, completion = 7, total = 18)
            insertV1Fact(db, "task_old_partial", "error")
            insertV1Usage(db, "task_old_partial", "error", prompt = 11, completion = null, total = null)
        }
    }

    private fun insertV1Fact(db: SqlDatabase, task: String, state: String) {
        val taskId = TaskId.parse(task)
        val ids = ChatTurnIds.of(taskId, 1)
        db.execute(
            """INSERT INTO __android_chat_turn_facts(
            fact_id,task_id,generation,state,session_id,assistant_id,block_id,receipt,committed_at
            ) VALUES(?,?,?,?,?,?,?,?,?)""",
            listOf(
                SqlValue.Text("chat_turn:$task"), SqlValue.Text(task), SqlValue.Integer(1), SqlValue.Text(state),
                SqlValue.Text(ChatTurnContract.sessionId(taskId)), SqlValue.Text(ids.assistantId),
                SqlValue.Text(ids.blockId), SqlValue.Text("receipt-$task"), SqlValue.Text(at.toString()),
            ),
        )
    }

    private fun insertV1Usage(db: SqlDatabase, task: String, status: String, prompt: Long, completion: Long?, total: Long?) {
        val taskId = TaskId.parse(task)
        val ids = ChatTurnIds.of(taskId, 1)
        db.execute(
            """INSERT INTO __android_chat_turn_usage(
            fact_id,task_id,generation,session_id,variant_id,provider,model,api_config_id,adapter,
            prompt_tokens,completion_tokens,total_tokens,reasoning_tokens,cached_tokens,cache_write_tokens,
            status,error_message,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            listOf(
                SqlValue.Text("chat_turn:$task"), SqlValue.Text(task), SqlValue.Integer(1),
                SqlValue.Text(ChatTurnContract.sessionId(taskId)), SqlValue.Text(ids.assistantId),
                SqlValue.Text("openai"), SqlValue.Text("gpt-test"), SqlValue.Text("config-old"), SqlValue.Text("openai_chat_completions"),
                SqlValue.Integer(prompt), completion.toSql(), total.toSql(), SqlValue.Null, SqlValue.Null, SqlValue.Null,
                SqlValue.Text(status), if (status == "error") SqlValue.Text("chat turn failed") else SqlValue.Null,
                SqlValue.Text(at.toString()),
            ),
        )
    }

    private fun Long?.toSql(): SqlValue = this?.let(SqlValue::Integer) ?: SqlValue.Null

    private companion object {
        /** Production v1 DDL snapshot preserved before the S3.11 v1→v2 source-label migration. */
        const val V1_SCHEMA_TABLE =
            "CREATE TABLE __android_chat_turn_schema(database TEXT PRIMARY KEY,version INTEGER NOT NULL)"
        const val V1_FACTS_TABLE = """CREATE TABLE __android_chat_turn_facts(
            fact_id TEXT PRIMARY KEY NOT NULL,task_id TEXT NOT NULL,generation INTEGER NOT NULL CHECK(generation>0),
            state TEXT NOT NULL CHECK(state IN ('success','error','cancelled')),
            session_id TEXT NOT NULL,assistant_id TEXT NOT NULL,block_id TEXT NOT NULL,
            receipt TEXT NOT NULL,committed_at TEXT NOT NULL,
            UNIQUE(task_id,generation))"""
        const val V1_ACKS_TABLE = """CREATE TABLE __android_chat_turn_acks(
            consumer_id TEXT NOT NULL,fact_id TEXT NOT NULL REFERENCES __android_chat_turn_facts(fact_id),
            acknowledged_at TEXT NOT NULL,PRIMARY KEY(consumer_id,fact_id))"""
        const val V1_USAGE_TABLE = """CREATE TABLE __android_chat_turn_usage(
            fact_id TEXT PRIMARY KEY NOT NULL REFERENCES __android_chat_turn_facts(fact_id),
            task_id TEXT NOT NULL,generation INTEGER NOT NULL CHECK(generation>0),
            session_id TEXT NOT NULL,variant_id TEXT NOT NULL,
            provider TEXT NOT NULL,model TEXT NOT NULL,api_config_id TEXT NOT NULL,adapter TEXT NOT NULL,
            prompt_tokens INTEGER,completion_tokens INTEGER,total_tokens INTEGER,reasoning_tokens INTEGER,
            cached_tokens INTEGER,cache_write_tokens INTEGER,status TEXT NOT NULL,error_message TEXT,
            created_at TEXT NOT NULL,UNIQUE(task_id,generation))"""
    }
}
