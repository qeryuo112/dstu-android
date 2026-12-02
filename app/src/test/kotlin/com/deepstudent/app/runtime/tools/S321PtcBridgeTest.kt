package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class S321PtcBridgeTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyEnabledBudgetedToolModelAdvertisesAndPreservesExistingPrompt(): Unit = runBlocking {
        for ((enable, budget, supportsTools) in listOf(
            Triple(false, 8uL, true),
            Triple(true, null, true),
            Triple(true, 8uL, false),
            Triple(true, 8uL, true),
        )) {
            S321PtcBridgeFixture(folder.newFolder(), S318LoopFrames.stop()).use { fixture ->
                val task = fixture.submit(enable, budget, supportsTools)
                val request = fixture.request(0)
                val expected = if (!supportsTools) {
                    emptyList()
                } else if (enable && budget != null) {
                    scopedNames
                } else {
                    listOf(ADD)
                }
                assertEquals(expected, request.toolNames())
                assertTrue(request["messages"].toString().contains("<selected_skill>synthetic</selected_skill>"))
                assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
                assertTrue(fixture.children().isEmpty())
            }
        }
    }

    @Test fun invalidPtcArgumentsNeverGetAnOuterTicket(): Unit = runBlocking {
        val bad = JsonValue.Object.from(add.asMap() + ("parent_task" to JsonValue.text("synthetic")))
        S321PtcBridgeFixture(folder.newFolder(), s321ToolFrames(RUN, bad), S318LoopFrames.stop()).use { fixture ->
            val task = fixture.submit()
            assertEquals(scopedNames, fixture.request(0).toolNames())
            assertEquals(JsonValue.text("ARGUMENTS_INVALID"), fixture.request(1).toolResult()["error"])
            val terminal = fixture.terminal(task)
            assertEquals(RuntimeState.COMPLETED, terminal.state)
            assertTrue(fixture.children().isEmpty())
            val owner = com.deepstudent.services.runtime.api.RuntimeTaskGeneration(task, terminal.ownership.generation)
            assertTrue(fixture.ledger.approvals(owner, null, 20).isEmpty())
            assertEquals("ARGUMENTS_INVALID", fixture.blocks().single().details.error)
        }
    }

    @Test fun approvedOuterChargesTheParentBeforeIssuingSeparateInnerTicket(): Unit = runBlocking {
        S321PtcBridgeFixture(folder.newFolder(), s321ToolFrames(RUN, add), S318LoopFrames.stop()).use { fixture ->
            val parent = fixture.submit()
            assertEquals(scopedNames, fixture.request(0).toolNames())
            val outer = fixture.ticket(parent)
            assertEquals(1, fixture.requests)
            assertEquals(1uL, fixture.reservedCalls())
            assertTrue(fixture.children().isEmpty())
            assertTrue(fixture.broker.decide(outer.address, true))
            val inner = fixture.ticket(parent, child = true)
            assertNotEquals(outer.address.task, inner.address.task)
            assertEquals("tool builtin-script_add for APP", inner.reviewText)
            assertEquals(2uL, fixture.reservedCalls())
            assertEquals(1, fixture.requests)
            assertTrue(fixture.broker.decide(inner.address, true))
            val envelope = fixture.request(1).toolResult()
            assertEquals(JsonValue.bool(false), envelope["result_materialized"])
            assertEquals(JsonValue.obj("sum" to JsonValue.integer(3)), envelope["result"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(parent).state)
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(inner.address.task.taskId).state)
            assertEquals(listOf("call-ptc"), fixture.blocks().map { it.storage.toolCallId })
        }
    }

    @Test fun depletedParentBudgetStopsBeforeChildCreation(): Unit = runBlocking {
        S321PtcBridgeFixture(folder.newFolder(), s321ToolFrames(RUN, add), S318LoopFrames.stop()).use { fixture ->
            val parent = fixture.submit(toolLimit = 1uL)
            assertEquals(scopedNames, fixture.request(0).toolNames())
            val outer = fixture.ticket(parent)
            assertTrue(fixture.broker.decide(outer.address, true))
            assertEquals(JsonValue.text("CHAT_BUDGET_TOOL_CALLS"), fixture.request(1).toolResult()["error"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(parent).state)
            assertTrue(fixture.children().isEmpty())
            assertEquals(1uL, fixture.reservedCalls())
            assertEquals("CHAT_BUDGET_TOOL_CALLS", fixture.blocks().single().details.error)
        }
    }

    @Test fun cancellingTheActualConversationDrainsTheInnerTicket(): Unit = runBlocking {
        S321PtcBridgeFixture(folder.newFolder(), s321ToolFrames(RUN, add)).use { fixture ->
            val parent = fixture.submit()
            assertEquals(scopedNames, fixture.request(0).toolNames())
            val outer = fixture.ticket(parent)
            assertTrue(fixture.broker.decide(outer.address, true))
            val inner = fixture.ticket(parent, child = true)
            assertEquals(RuntimeCancelResult.Requested(parent), fixture.cancel(parent))
            assertEquals(RuntimeState.CANCELLED, fixture.terminal(parent).state)
            val child = fixture.terminal(inner.address.task.taskId)
            assertEquals(RuntimeState.CANCELLED, child.state)
            assertNull(child.ownership.leaseUntil)
            assertTrue(fixture.broker.pending().first().isEmpty())
            assertEquals(RuntimeApprovalState.CANCELLED, fixture.ledger.approvals(inner.address.task, null, 20).single().state)
            assertTrue(fixture.blocks().isEmpty())
            assertEquals(1, fixture.requests)
        }
    }

    private fun JsonValue.Object.toolNames(): List<String> = (this["tools"] as? JsonValue.Array)?.values.orEmpty().map { tool ->
        val function = (tool as JsonValue.Object)["function"] as JsonValue.Object
        (function["name"] as JsonValue.Text).value
    }

    private fun JsonValue.Object.toolResult(): JsonValue.Object {
        val last = (this["messages"] as JsonValue.Array).values.last() as JsonValue.Object
        assertEquals(JsonValue.text("tool"), last["role"])
        return JsonValue.parseObject((last["content"] as JsonValue.Text).value)
    }

    private companion object {
        const val ADD = "builtin-script_add"
        const val RUN = "builtin-ptc_run"
        val scopedNames = listOf(ADD, RUN, "builtin-ptc_object_read")
        val add = JsonValue.Object.Builder().put("script", "call('builtin-script_add',{a:1,b:2}).output").put("max_calls", 1).build()
    }
}
