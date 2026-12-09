package com.deepstudent.app.runtime.tools

import android.os.Process
import com.deepstudent.app.DstuApplication
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.platform.database.DatabaseRegistry
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.script.backend.ScriptReceipt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.time.Instant

internal class S321FormalPtcDeviceFixture(private val app: DstuApplication) {
    suspend fun withEnabled(run: suspend S318FormalChatToolLoopFixture.() -> Unit) = withS318FormalChat(app) {
        val now = Instant.now().toString()
        app.storage().chatRepository.save(ChatConversation(ChatSession(sessionId, "general_chat", now, now), emptyList(), emptyList()))
        app.agentPtc().enable(sessionId).use { run() }
    }

    suspend fun children(parent: TaskId): List<TaskId> = withContext(Dispatchers.IO) {
        val database = app.storage().activeRoot.resolve("databases/runtime.db")
        DatabaseRegistry.openLocal(database).use { db ->
            db.query(
                "SELECT task_id FROM runtime_tasks WHERE kind=? AND json_extract(payload,'$.parent.taskId')=? ORDER BY task_id",
                listOf(SqlValue.Text(MainPtcChildTasks.KIND.value), SqlValue.Text(parent.value)),
            ) { TaskId.parse(it.text(0)) }
        }
    }

    suspend fun childTicket(parent: TaskId): CapabilityTicket {
        val runtime = app.runtime()
        val owner = runtime.controller
        val ticket = withTimeout(15_000) {
            runtime.capabilities.pending().first { tickets -> tickets.any { it.address.task.taskId != parent } }
                .single { it.address.task.taskId != parent }
        }
        val child = checkNotNull(owner.snapshot(ticket.address.task.taskId))
        assertEquals(MainPtcChildTasks.KIND, child.kind)
        assertEquals(RuntimeState.WAITING_APPROVAL, child.state)
        assertEquals(runtime.ownerId, child.ownership.ownerId)
        assertEquals(child.ownership.generation, ticket.address.task.generation)
        assertEquals("tool builtin-script_add for APP", ticket.reviewText)
        assertEquals("APP", ticket.binding.target.value)
        assertEquals(Process.myUid(), ticket.binding.uid)
        assertTrue(ticket.binding.caller.value.startsWith("caller.script."))
        assertEquals(listOf(child.taskId), children(parent))
        return ticket
    }

    suspend fun receipt(owner: RuntimeTaskGeneration, state: RuntimeState): ScriptReceipt {
        val runtime = app.runtime()
        val task = checkNotNull(runtime.controller.snapshot(owner.taskId))
        assertSettled(task, owner, state)
        val fact = checkNotNull(runtime.script.ptcReceipts.findReceipt(owner.taskId, owner.generation))
        assertEquals(task.execution.businessFactId, fact.factId)
        assertEquals(task.execution.receipt, fact.receipt)
        return fact
    }

    suspend fun settled(id: TaskId, state: RuntimeState): RuntimeTaskGeneration {
        val task = checkNotNull(app.runtime().controller.snapshot(id))
        return RuntimeTaskGeneration(id, task.ownership.generation).also { assertSettled(task, it, state) }
    }

    suspend fun assertNoLiveTickets(vararg owners: RuntimeTaskGeneration) {
        val runtime = app.runtime()
        assertTrue(runtime.capabilities.pending().first().none { it.address.task in owners })
        for (owner in owners) assertTrue(!runtime.capabilities.revoke(owner))
    }

    private fun assertSettled(task: RuntimeSnapshot, owner: RuntimeTaskGeneration, state: RuntimeState) {
        assertEquals(owner.taskId, task.taskId)
        assertEquals(owner.generation, task.ownership.generation)
        assertEquals(state, task.state)
        assertNull(task.ownership.ownerId)
        assertNull(task.ownership.leaseUntil)
    }
}

internal object S321FormalPtcFrames {
    const val RUN = "builtin-ptc_run"
    const val READ = "builtin-ptc_object_read"
    const val RUN_ID = "ptc-run"
    const val PAGE_LIMIT = 1_021
    const val CALL_ADD = "call('builtin-script_add', {a:1,b:2})"

    fun run(script: String, id: String = RUN_ID) = tool(
        RUN,
        id,
        JsonValue.Object.Builder().put("script", script).put("max_calls", 1).put("timeout_secs", 60).build(),
    )

    fun read(handle: JsonValue.Object, offset: Long, id: String) = tool(
        READ,
        id,
        JsonValue.Object.Builder().put("object_handle", handle).put("offset", offset).put("limit", PAGE_LIMIT).build(),
    )

    fun stop() = s318Sse(s318WithUsage(S318LoopFrames.stop(), 6, 2))

    fun handle(bytes: ByteArray): JsonValue.Object {
        val sha = Digests.sha256Hex(bytes)
        return JsonValue.Object.Builder().put("id", "ptc-result:$sha").put("sha256", sha).put("size_bytes", bytes.size).build()
    }

    private fun tool(name: String, id: String, arguments: JsonValue.Object): List<String> {
        val call = JsonValue.Object.Builder().put("index", 0).put("id", id).put("type", "function")
            .put("function", JsonValue.Object.Builder().put("name", name).put("arguments", arguments.literal()).build()).build()
        return s318WithUsage(
            listOf(
                """{"choices":[{"delta":{"tool_calls":[${call.literal()}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                "[DONE]",
            ),
            6,
            2,
        )
    }
}

internal suspend fun MockWebServer.s321Request(model: ChatGenerationModel): JsonValue.Object = s318Request(model) { advertised ->
    val tools = (advertised as JsonValue.Array).values.map { it as JsonValue.Object }
    val device = expectedUnpreparedDeviceTools()
    val expected = expectedFormalChatTools().dropLast(device.size)
    assertEquals(expected, tools.take(expected.size))
    assertEquals(device, tools.takeLast(device.size))
    val names = tools.drop(expected.size).dropLast(device.size).map { tool ->
        ((tool["function"] as JsonValue.Object)["name"] as JsonValue.Text).value
    }
    assertEquals(listOf(S321FormalPtcFrames.RUN, S321FormalPtcFrames.READ), names)
}

internal fun JsonValue.Object.s321Result(callId: String): JsonValue.Object {
    val messages = (this["messages"] as JsonValue.Array).values.map { it as JsonValue.Object }
    val tool = messages.last()
    assertEquals(JsonValue.text("tool"), tool["role"])
    assertEquals(JsonValue.text(callId), tool["tool_call_id"])
    val declaration = messages[messages.lastIndex - 1]
    assertEquals(JsonValue.text("assistant"), declaration["role"])
    val call = (declaration["tool_calls"] as JsonValue.Array).values.single() as JsonValue.Object
    assertEquals(JsonValue.text(callId), call["id"])
    return JsonValue.parseObject((tool["content"] as JsonValue.Text).value)
}
