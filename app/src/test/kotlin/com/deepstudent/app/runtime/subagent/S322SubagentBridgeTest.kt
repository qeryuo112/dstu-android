package com.deepstudent.app.runtime.subagent

import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentStatus
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class S322SubagentBridgeTest {
    @Test fun approveTwoRealChildrenAndSettleOneParentUsageLedger(): Unit = runBlocking {
        fixture(
            s322ToolReply("call-A" to S322_FIRST_TASK, "call-B" to S322_SECOND_TASK),
            s322Stop("child summary", 4, 2),
            ProviderReplayReply.rejection(503),
            s322Stop("parent done", 3, 1),
        ).use { host ->
            val id = host.submit(maxRounds = 4)
            assertAdvertised(host.request(0))
            val first = host.ticket(id)
            assertEquals("tool $S322_TOOL for APP", first.reviewText)
            assertEquals(1, host.requests)
            assertEquals(0L, host.childRows())
            assertTrue(host.broker.decide(first.address, allow = true))
            assertChild(host.request(1), S322_FIRST_TASK)
            val second = host.ticket(id, first.address)
            assertEquals(first.address.task, second.address.task)
            assertEquals(first.binding.resource, second.binding.resource)
            assertEquals(2, host.requests)
            assertTrue(host.broker.decide(second.address, allow = true))
            assertChild(host.request(2), S322_SECOND_TASK)
            val results = host.request(3).s322Messages().filter { it["role"] == JsonValue.text("tool") }
            assertEquals(listOf("call-A", "call-B").map(JsonValue::text), results.map { it["tool_call_id"] })
            val envelopes = results.map { JsonValue.parseObject((it["content"] as JsonValue.Text).value) }
            assertEquals(listOf("completed", "failed").map(JsonValue::text), envelopes.map { it["status"] })
            assertEquals(JsonValue.text("child summary"), envelopes[0]["final_output"])
            assertEquals(JsonValue.text("worker_failed"), envelopes[1]["error"])
            val terminal = host.terminal(id)
            assertEquals(RuntimeState.COMPLETED, terminal.state)
            assertEquals(listOf(listOf("9", "4", "13", "api")), host.receivedUsage(id))
            assertEquals(4, host.requests)
            assertEquals(2L, host.childRows())
            val owner = first.address.task
            host.disable()
            val inbox = host.authority.inbox(host.session, owner)
            assertEquals(setOf(SubagentStatus.COMPLETED, SubagentStatus.FAILED), inbox.map { it.status }.toSet())
            assertEquals(envelopes.toSet(), inbox.map { it.envelope }.toSet())
            host.openChatAgain().use { db ->
                assertEquals(listOf(1L, 1L), db.query("SELECT attempt_count FROM completion_outbox ORDER BY run_id") { it.long(0) })
            }
            for (result in inbox) {
                assertEquals(SubagentDelivery.ALREADY_DELIVERED, host.authority.deliver(host.session, owner, result.run.runId))
            }
            val stale = RuntimeTaskGeneration(id, owner.generation + 1)
            assertTrue(host.authority.inbox(host.session, stale).isEmpty())
            assertEquals(SubagentDelivery.REJECTED, host.authority.deliver(host.session, stale, inbox.first().run.runId))
            assertEquals(inbox, host.authority.inbox(host.session, owner))
        }
    }

    @Test fun exhaustedParentRoundsCannotStartAnyChild(): Unit = runBlocking {
        fixture(s322ToolReply("call-A" to S322_FIRST_TASK)).use { host ->
            val id = host.submit(maxRounds = 1)
            assertAdvertised(host.request(0))
            val ticket = host.ticket(id)
            assertEquals(0L, host.childRows())
            assertTrue(host.broker.decide(ticket.address, allow = true))
            assertEquals(RuntimeState.FAILED, host.terminal(id).state)
            assertEquals("CHAT_BUDGET_ROUNDS", host.blocks().single().details.error)
            assertEquals(1, host.requests)
            assertEquals(0L, host.childRows())
            assertTrue(host.authority.inbox(host.session, ticket.address.task).isEmpty())
        }
    }

    private fun fixture(vararg replies: ProviderReplayReply) =
        S322SubagentBridgeFixture(Files.createTempDirectory("s322-bridge-").toFile(), *replies)

    private fun S322SubagentBridgeFixture.childRows() = chat.query("SELECT count(*) FROM subagent_task") { it.long(0) }.single()

    private fun assertAdvertised(request: JsonValue.Object) {
        val tools = (request["tools"] as JsonValue.Array).values.map { (it as JsonValue.Object)["function"] as JsonValue.Object }
        val names = tools.map { it["name"] }
        assertTrue("subagent was not advertised in the enabled real chat", JsonValue.text(S322_TOOL) in names)
        assertTrue(JsonValue.text("builtin-workspace_propose_edit") in names)
        val schema = tools.single { it["name"] == JsonValue.text(S322_TOOL) }["parameters"] as JsonValue.Object
        assertEquals(JsonValue.bool(false), schema["additionalProperties"])
    }

    private fun assertChild(request: JsonValue.Object, task: String) {
        assertEquals(JsonValue.text("gpt-4o-mini"), request["model"])
        val messages = request.s322Messages()
        assertEquals(listOf("system", "user").map(JsonValue::text), messages.map { it["role"] })
        assertEquals(JsonValue.text(task), messages[1]["content"])
        assertTrue(messages.all { it.keys().toSet() == setOf("role", "content") })
        assertFalse(S322_PARENT_TEXT in request.literal())
        assertFalse(request.containsKey("tools"))
        assertFalse(request.containsKey("tool_choice"))
    }
}

private fun JsonValue.Object.s322Messages() = (this["messages"] as JsonValue.Array).values.map { it as JsonValue.Object }
