package com.deepstudent.app.runtime.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class S318FormalChatToolLoopDeviceTest {
    private lateinit var app: DstuApplication

    @Before
    fun requireIsolatedApp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.deepstudent.app.s2device", target.packageName)
        app = target.applicationContext as DstuApplication
        assertEquals("com.deepstudent.app.s2device", app.packageName)
    }

    @Test fun officialConversationContinuesWithOrderedResultsAndUsage(): Unit = runBlocking {
        withS318FormalChat(app) {
            val atSecondRequest = CompletableDeferred<Result<List<String>>>()
            val allowFinal = responseGate()
            val peer = peer(
                { s318Sse(firstRound()) },
                {
                    atSecondRequest.complete(runCatching { committedToolIds() })
                    allowFinal.awaitS318Response(s318WithUsage(S318LoopFrames.stop(), 10, 3))
                },
            )
            val model = model(peer)
            submit(model)
            val first = peer.s318Request(model)
            val tickets = approvePair(peer)
            val next = peer.s318Request(model)
            val committed = withTimeout(10_000) { atSecondRequest.await() }.getOrThrow()
            assertEquals("the second HTTP request must see the committed batch in order", PAIR.map { it.id }, committed)
            assertContinuation(first, next, "adding", PAIR)
            allowFinal.countDown()

            val owner = await(RuntimeState.COMPLETED)
            val stored = history()
            val assistant = stored.messages.single { it.role == "assistant" }
            val blocks = stored.blocks.filter { it.messageId == assistant.id }
            assertEquals(listOf("content", "mcp_tool", "mcp_tool", "content"), blocks.map { it.type })
            assertEquals(listOf("adding", "done"), blocks.mapNotNull { it.details.content })
            assertEquals(blocks.map { it.id }, assistant.blockIds)
            assertStoredCalls(blocks.filter { it.type == "mcp_tool" }, PAIR)
            assertEquals(listOf(S318FormalUsage(16, 5, 21, "api", "success")), receipts())
            assertEquals(listOf("success"), factStates(owner))
            assertApprovedExactly(owner, tickets)
            assertEquals(2, peer.requestCount)
        }
    }

    @Test fun cancelDuringApprovalPreventsExecutionAndContinuation(): Unit = runBlocking {
        withS318FormalChat(app) {
            val peer = peer({ s318Sse(firstRound()) })
            val model = model(peer)
            submit(model)
            peer.s318Request(model)
            val pending = ticket()
            assertBeforeApproval(peer, pending)
            cancel()

            val owner = await(RuntimeState.CANCELLED)
            assertApprovalRows(owner, pending to RuntimeApprovalState.CANCELLED)
            assertTrue(pendingAddresses().isEmpty())
            assertFalse(approve(pending))
            assertTrue(authorizedIds(owner).isEmpty())
            assertTrue(committedToolIds().isEmpty())
            assertEquals(listOf("cancelled"), factStates(owner))
            assertEquals(1, peer.requestCount)
        }
    }

    @Test fun roundAndToolBudgetsRefuseExtraWork(): Unit = runBlocking {
        withS318FormalChat(app) {
            val peer = peer({ s318Sse(firstRound()) })
            val model = model(peer, maxRounds = 1)
            submit(model)
            peer.s318Request(model)
            val tickets = approvePair(peer)
            val owner = await(RuntimeState.FAILED)
            assertEquals(PAIR.map { it.id }, committedToolIds())
            assertStoredCalls(history().blocks.filter { it.type == "mcp_tool" }, PAIR)
            assertApprovedExactly(owner, tickets)
            assertBudgetDenial(peer, owner, model, reservedCalls = 2uL)
        }
        withS318FormalChat(app) {
            val peer = peer({ s318Sse(firstRound()) })
            val model = model(peer, maxToolCalls = 1uL)
            submit(model)
            peer.s318Request(model)
            val owner = await(RuntimeState.FAILED)
            assertNoToolWork(owner)
            assertBudgetDenial(peer, owner, model, reservedCalls = 0uL)
        }
    }

    @Test fun truncatedDeclarationDoesNotRequestApproval(): Unit = runBlocking {
        for (frames in listOf(S318LoopFrames.length(), S318LoopFrames.truncatedEof())) {
            withS318FormalChat(app) {
                val peer = peer({ s318Sse(frames) })
                val model = model(peer)
                submit(model)
                peer.s318Request(model)
                val owner = await(RuntimeState.INTERRUPTED)
                assertNoToolWork(owner)
                assertTrue("truncation must not publish a completion fact", factStates(owner).isEmpty())
                assertEquals(1, peer.requestCount)
            }
        }
    }

    @Test fun independentVariantsShareOneApprovalLane(): Unit = runBlocking {
        withS318FormalChat(app) {
            val allowB = responseGate()
            val a = peer({ s318Sse(oneCall("adding A", VARIANT_A)) })
            val b = peer({ allowB.awaitS318Response(oneCall("adding B", VARIANT_B)) }, { s318Sse(S318LoopFrames.stop()) })
            val modelA = model(a, name = "gpt-4o-mini")
            val modelB = model(b, name = "gpt-4.1-mini")
            submit(modelA, modelB)
            a.s318Request(modelA)
            val firstB = b.s318Request(modelB)
            val ticketA = ticket()
            assertBeforeApproval(a, ticketA)
            allowB.countDown()

            assertEquals(S318FormalBudget(1, 1uL), awaitToolReservation(modelB))
            assertEquals("B reserved a tool while A still owns the only approval", listOf(ticketA.address), pendingAddresses())
            assertApprovalRows(ticketA.address.task, ticketA to RuntimeApprovalState.PENDING)
            assertTrue(authorizedIds(ticketA.address.task).isEmpty())
            assertTrue(committedToolIds().isEmpty())
            assertEquals(1, a.requestCount)
            assertEquals(1, b.requestCount)
            val live = history().messages.single { it.role == "assistant" }.variantItems().orEmpty().associateBy { it.configId }
            val idA = checkNotNull(live.getValue(modelA.configId).id)
            val idB = checkNotNull(live.getValue(modelB.configId).id)
            assertEquals("streaming", live.getValue(modelB.configId).status)
            cancelVariant(idA)

            val ticketB = ticket(after = ticketA.address)
            assertNotEquals(ticketA.address.id, ticketB.address.id)
            assertNotEquals(ticketA.binding.fingerprint, ticketB.binding.fingerprint)
            assertEquals(ticketA.address.task, ticketB.address.task)
            assertBeforeApproval(b, ticketB)
            assertApprovalRows(ticketA.address.task, ticketA to RuntimeApprovalState.CANCELLED, ticketB to RuntimeApprovalState.PENDING)
            assertFalse(approve(ticketA))
            assertTrue(approve(ticketB))
            assertContinuation(firstB, b.s318Request(modelB), "adding B", listOf(VARIANT_B))

            val owner = await(RuntimeState.COMPLETED)
            val final = history()
            val assistant = final.messages.single { it.role == "assistant" }
            val variants = assistant.variantItems().orEmpty().associate { it.id to it.status }
            assertEquals(mapOf(idA to "cancelled", idB to "success"), variants)
            assertEquals(idB, assistant.links.activeVariantId)
            val tools = final.blocks.filter { it.type == "mcp_tool" }
            assertStoredCalls(tools, listOf(VARIANT_B))
            assertEquals(idB, tools.single().details.variantId)
            assertTrue(final.blocks.any { it.details.variantId == idB && it.details.content == "done" })
            assertApprovalRows(owner, ticketA to RuntimeApprovalState.CANCELLED, ticketB to RuntimeApprovalState.APPROVED)
            assertEquals(listOf("${ticketB.address.id.value}.start"), authorizedIds(owner))
            assertTrue(pendingAddresses().isEmpty())
            assertEquals(1, a.requestCount)
            assertEquals(2, b.requestCount)
        }
    }

    private suspend fun S318FormalChatToolLoopFixture.approvePair(peer: MockWebServer): List<CapabilityTicket> {
        val first = ticket()
        assertBeforeApproval(peer, first)
        assertTrue(approve(first))
        val second = ticket(after = first.address)
        assertBeforeApproval(peer, second)
        assertNotEquals(first.address.id, second.address.id)
        assertNotEquals(first.binding.fingerprint, second.binding.fingerprint)
        assertEquals(first.address.task, second.address.task)
        assertTrue(approve(second))
        return listOf(first, second)
    }

    private suspend fun S318FormalChatToolLoopFixture.assertBeforeApproval(peer: MockWebServer, ticket: CapabilityTicket) {
        assertEquals(listOf(ticket.address), pendingAddresses())
        assertEquals("no continuation may start while approval is pending", 1, peer.requestCount)
        assertTrue("no partial tool batch may be committed while approval is pending", committedToolIds().isEmpty())
    }

    private suspend fun S318FormalChatToolLoopFixture.assertApprovedExactly(owner: RuntimeTaskGeneration, tickets: List<CapabilityTicket>) {
        assertApprovalRows(owner, *tickets.map { it to RuntimeApprovalState.APPROVED }.toTypedArray())
        assertEquals(tickets.map { "${it.address.id.value}.start" }, authorizedIds(owner))
        assertTrue(pendingAddresses().isEmpty())
    }

    private suspend fun S318FormalChatToolLoopFixture.assertNoToolWork(owner: RuntimeTaskGeneration) {
        assertApprovalRows(owner)
        assertTrue(authorizedIds(owner).isEmpty())
        assertTrue(pendingAddresses().isEmpty())
        assertTrue(committedToolIds().isEmpty())
    }

    private fun S318FormalChatToolLoopFixture.assertBudgetDenial(
        peer: MockWebServer,
        owner: RuntimeTaskGeneration,
        model: ChatGenerationModel,
        reservedCalls: ULong,
    ) {
        assertEquals(listOf("error"), factStates(owner))
        assertEquals(listOf(S318FormalUsage(6, 2, 8, "api", "error")), receipts())
        assertEquals(S318FormalBudget(1, reservedCalls), budget(model))
        assertEquals(1, peer.requestCount)
    }

    private fun assertContinuation(first: JsonValue.Object, next: JsonValue.Object, text: String, calls: List<ExpectedCall>) {
        assertEquals(first["tools"], next["tools"])
        val initial = first.objects("messages")
        val messages = next.objects("messages")
        assertEquals(initial, messages.take(initial.size))
        val tail = messages.drop(initial.size)
        assertEquals(listOf("assistant") + List(calls.size) { "tool" }, tail.map { it.text("role") })
        val declaration = tail.first()
        assertEquals(text, declaration.text("content"))
        val emitted = declaration.objects("tool_calls")
        assertEquals(calls.map { it.id }, emitted.map { it.text("id") })
        for ((call, wire) in calls.zip(emitted)) {
            assertEquals("function", wire.text("type"))
            val function = wire["function"] as JsonValue.Object
            assertEquals(S316BuiltinToolCatalog.ADD, function.text("name"))
            assertEquals(call.input, JsonValue.parseObject(function.text("arguments")))
        }
        val results = tail.drop(1)
        assertEquals(calls.map { it.id }, results.map { it.text("tool_call_id") })
        assertEquals(calls.map { it.output.canonical() }, results.map { it.text("content") })
        assertEquals(List(calls.size) { S316BuiltinToolCatalog.ADD }, results.map { it.text("name") })
    }

    private fun assertStoredCalls(rows: List<ChatBlock>, calls: List<ExpectedCall>) {
        assertEquals(calls.map { it.id }, rows.map { it.storage.toolCallId })
        assertEquals(List(calls.size) { S316BuiltinToolCatalog.ADD }, rows.map { it.details.toolName })
        assertEquals(calls.map { it.input }, rows.map { it.details.toolInput })
        assertEquals(calls.map { it.output }, rows.map { it.details.toolOutput })
        assertEquals(List(calls.size) { "success" }, rows.map { it.status })
        rows.forEach { assertNull(it.storage.roundText) }
    }

    private fun JsonValue.Object.objects(key: String) = (this[key] as JsonValue.Array).values.map { it as JsonValue.Object }
    private fun JsonValue.Object.text(key: String) = (this[key] as JsonValue.Text).value

    private data class ExpectedCall(val id: String, val a: Long, val b: Long, val sum: Long) {
        val input get() = JsonValue.obj("a" to JsonValue.integer(a), "b" to JsonValue.integer(b))
        val output get() = JsonValue.obj("sum" to JsonValue.integer(sum))
    }

    private companion object {
        val PAIR = listOf(ExpectedCall("call-A", -2, 5, 3), ExpectedCall("call-B", 7, 4, 11))
        val VARIANT_A = ExpectedCall("variant-A", 1, 2, 3)
        val VARIANT_B = ExpectedCall("variant-B", 8, 4, 12)

        fun firstRound() = s318WithUsage(S318LoopFrames.toolCalls(), 6, 2)

        fun oneCall(text: String, call: ExpectedCall) = listOf(
            """{"choices":[{"delta":{"content":"$text"}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"${call.id}","type":"function","function":{"name":"${S316BuiltinToolCatalog.ADD}","arguments":${JsonValue.text(
                call.input.literal(),
            ).literal()}}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
    }
}
