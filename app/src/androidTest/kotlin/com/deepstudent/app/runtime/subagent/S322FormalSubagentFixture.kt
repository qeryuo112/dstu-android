package com.deepstudent.app.runtime.subagent

import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.agent.agentWorkspace
import com.deepstudent.app.runtime.fixtureModel
import com.deepstudent.app.runtime.tools.S318FormalChatToolLoopFixture
import com.deepstudent.app.runtime.tools.withS318FormalChat
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.subagent.SubagentResult
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseRegistry
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.time.Instant

internal class S322FormalSubagentFixture(private val app: DstuApplication) {
    suspend fun withSelected(depth: Int? = null, run: suspend S318FormalChatToolLoopFixture.(AutoCloseable) -> Unit) =
        withS318FormalChat(app) {
            val now = Instant.now().toString()
            val metadata = depth?.let { JsonValue.obj("subagent_depth" to JsonValue.integer(it.toLong())) }
            val session =
                ChatSession(
                    sessionId,
                    "general_chat",
                    now,
                    now,
                    details = com.deepstudent.features.chat.api.SessionDetails(metadata = metadata),
                )
            app.storage().chatRepository.save(ChatConversation(session, emptyList(), emptyList()))
            app.agentWorkspace(sessionId).select()
            app.agentSubagents().enable(sessionId).use { run(it) }
        }

    suspend fun host() = app.agentSubagents()

    suspend fun reopenInbox(sessionId: String, owner: RuntimeTaskGeneration): List<SubagentResult> = withContext(Dispatchers.IO) {
        val storage = app.storage()
        val path = storage.activeRoot.resolve("databases/chat_v2.db")
        DatabaseRegistry.openShared(path, SharedDatabase.CHAT_V2, BundledMigrationSource(app)).use { db ->
            MainSubagentAuthority(app.runtime().ledger, storage.agentWorkspace, { db }, SystemWallClock, NoopLogger).inbox(sessionId, owner)
        }
    }

    suspend fun rows(owner: RuntimeTaskGeneration) = withContext(Dispatchers.IO) {
        app.storage().chatDatabase().query(
            """SELECT r.state,o.payload_json,o.state,o.attempt_count FROM __android_subagent_runs r
               LEFT JOIN completion_outbox o ON o.run_id=r.run_id
               WHERE r.parent_task=? AND r.generation=? ORDER BY r.run_id""",
            listOf(SqlValue.Text(owner.taskId.value), SqlValue.Integer(owner.generation)),
        ) { row ->
            FormalChildRow(
                row.text(0),
                if (row.isNull(1)) null else JsonValue.parseObject(row.text(1)),
                if (row.isNull(2)) null else row.text(2),
                if (row.isNull(3)) null else row.long(3),
            )
        }
    }

    suspend fun assertNoLiveParent(owner: RuntimeTaskGeneration) {
        val runtime = app.runtime()
        val snapshot = checkNotNull(runtime.controller.snapshot(owner.taskId))
        assertEquals(owner.generation, snapshot.ownership.generation)
        assertNull(snapshot.ownership.ownerId)
        assertNull(snapshot.ownership.leaseUntil)
        assertTrue(runtime.capabilities.pending().first().none { it.address.task == owner })
        assertFalse(runtime.capabilities.revoke(owner))
    }
}

internal data class FormalChildRow(val state: String, val payload: JsonValue.Object?, val deliveryState: String?, val attempts: Long?)

internal object S322FormalSubagentFrames {
    const val TOOL = "builtin-subagent_call"
    const val A = "s322-call-a"
    const val B = "s322-call-b"
    const val TASK_A = "summarize synthetic input one"
    const val TASK_B = "summarize synthetic input two"
    const val OUTPUT = "合成子任务结果"

    fun task(value: String) = JsonValue.obj("task" to JsonValue.text(value))

    fun calls(vararg declarations: Pair<String, JsonValue.Object>): List<String> {
        val calls = declarations.mapIndexed { index, (id, args) ->
            val function = JsonValue.obj("name" to JsonValue.text(TOOL), "arguments" to JsonValue.text(args.literal()))
            JsonValue.Object.Builder().put("index", index).put("id", id).put("type", "function").put("function", function).build()
        }
        return listOf(
            """{"choices":[{"delta":{"tool_calls":${JsonValue.array(calls).literal()}}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            usage(2, 1),
            "[DONE]",
        )
    }

    fun stop(text: String, input: Int, output: Int) = listOf(
        """{"choices":[{"delta":{"content":${JsonValue.text(text).literal()}}}]}""",
        """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
        usage(input, output),
        "[DONE]",
    )

    fun sseBody(frames: List<String>) = frames.joinToString(separator = "") { "data: $it\n\n" }

    private fun usage(input: Int, output: Int) =
        """{"choices":[],"usage":{"prompt_tokens":$input,"completion_tokens":$output,"total_tokens":${input + output}}}"""
}

internal fun S318FormalChatToolLoopFixture.s322HoldModel(peer: S322FormalSubagentOpenPeer): ChatGenerationModel {
    val base = "${peer.origin}/v1"
    val config = "cfg_s322_hold"
    val name = "gpt-4o-mini"
    val route = JsonValue.parseObject(
        """{
            "vendor":{"id":"vendor","providerType":"custom","name":"synthetic held peer","baseUrl":"$base","authMode":"none",
                "protocol":"openai_chat_completions","headers":{}},
            "profile":{"id":"$config","vendorId":"vendor","model":"$name","label":"$name","adapter":"general",
                "protocol":"openai_chat_completions","parameters":{"maxOutputTokens":512,"temperature":0,"extraBody":{}},
                "reasoning":{},"enabled":true,"status":"active","isBuiltin":false,
                "capabilities":{"text":true,"streaming":true,"tools":true,"images":false,"audio":false,"video":false},
                "features":{"reasoning":false,"embeddings":false,"imageGeneration":false,"reranking":false,"favorite":false}}
           }""",
    )
    return ChatGenerationModel(name, config, route, ChatRunBudget(sessionId, maxRounds = 3), confirmation = fixtureModel(base, name))
}

internal fun JsonValue.Object.s322ToolNames(): List<JsonValue?> = (this["tools"] as? JsonValue.Array)?.values.orEmpty().map {
    ((it as JsonValue.Object)["function"] as JsonValue.Object)["name"]
}

internal fun JsonValue.Object.s322Messages() = (this["messages"] as JsonValue.Array).values.map { it as JsonValue.Object }

internal fun assertS322Child(body: JsonValue.Object, task: String) {
    assertNull(body["tools"])
    assertNull(body["tool_choice"])
    val messages = body.s322Messages()
    assertEquals(listOf("system", "user").map(JsonValue::text), messages.map { it["role"] })
    assertTrue(messages.all { it.keys().toSet() == setOf("role", "content") })
    assertEquals(JsonValue.text(task), messages.last()["content"])
    assertFalse(body.literal().contains("Add the integer pairs"))
}
