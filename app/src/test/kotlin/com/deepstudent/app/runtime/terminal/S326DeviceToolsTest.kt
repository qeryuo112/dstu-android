package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.runtime.automation.AutomationSessions
import com.deepstudent.app.runtime.tools.S318LoopFrames
import com.deepstudent.app.runtime.tools.s321ToolFrames
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.tools.api.ToolApproval
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolExecutionGate
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTurnState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class S326DeviceToolsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun terminalToolsAreAdvertisedInInteractiveChatAndOpeningWaitsForApproval(): Unit = runBlocking {
        val pty = S326DeviceToolsPty()
        deviceChat(
            folder.newFolder(),
            s321ToolFrames(OPEN_TERMINAL, nameArg, "call-s326-open"),
            s321ToolFrames(SCREEN_TERMINAL, deviceArgs("session_id", pty.id.value), "call-s326-screen"),
            S318LoopFrames.stop(),
            terminal = pty.owner,
        ).use { fixture ->
            val task = fixture.submit(CHAT)
            val request = fixture.request(0)
            assertTrue(OPEN_TERMINAL in request.deviceToolNames())
            assertTrue(SCREEN_TERMINAL in request.deviceToolNames())
            assertTrue(CLOSE_TERMINAL in request.deviceToolNames())
            assertEquals(setOf("session_name"), request.deviceProperties(OPEN_TERMINAL))
            assertEquals(setOf("session_id"), request.deviceProperties(SCREEN_TERMINAL))
            assertEquals(setOf("session_id"), request.deviceProperties(CLOSE_TERMINAL))
            val ticket = fixture.ticket(task)
            assertEquals(RuntimeState.WAITING_APPROVAL, fixture.controller.snapshot(task)?.state)
            assertEquals("APP", ticket.binding.target.value)
            assertEquals(S326_OWNER_UID, ticket.binding.uid)
            assertEquals("terminal.${Digests.sha256HexUtf8(CHAT)}", ticket.binding.resource.value)
            assertTrue(checkNotNull(ticket.reviewText).contains("打开名称为 $NAME"))
            assertTrue(pty.sessions.value.isEmpty())
            checkUnregistered(fixture, ticket)
            assertTrue(fixture.broker.decide(ticket.address, true))
            assertFalse(fixture.broker.decide(ticket.address, true))
            assertEquals(JsonValue.text("pty-s326"), fixture.request(1).deviceToolResult().deviceData()["sessionId"])
            assertEquals(pty.id, pty.owner.agentOwned.value.single().id)

            val read = fixture.ticket(task, ticket.address)
            assertTrue(checkNotNull(read.reviewText).contains(pty.id.value))
            assertFalse(read.reviewText.orEmpty().contains("visible-terminal"))
            assertTrue(fixture.broker.decide(read.address, true))
            val result = fixture.request(2).deviceToolResult()
            assertEquals(JsonValue.text("external"), result["provenance"])
            assertScreen(result.deviceData())
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertEquals(result, fixture.toolBlocks(CHAT).last().details.toolOutput)
            val log = fixture.logger.records.filter { it.event == "tools.terminal" }
            assertEquals(setOf("open", "screen"), log.map { (it.fields["phase"] as JsonValue.Text).value }.toSet())
            assertTrue(log.all { it.taskId == task && it.correlationId?.value == pty.id.value })
            assertTrue(log.none { it.fields.canonical().contains("visible-terminal") || it.fields.canonical().contains(NAME) })
        }
    }

    @Test fun foreignChatAndManualTakeoverRefuseReadsAndClosesWhileTheUserRetainsTheId(): Unit = runBlocking {
        val pty = S326DeviceToolsPty()
        val id = pty.owner.openForAgent(CHAT, NAME)
        tryScreenAndClose(pty, "sess_s326_other")
        assertTrue(pty.owner.takeOver(id))
        tryScreenAndClose(pty, CHAT)
        assertNotNull(pty.owner.observe(id))
        assertEquals(id, pty.sessions.value.single().id)
    }

    @Test fun headlessChatCannotAdvertiseOrInvokeTheDeviceTools(): Unit = runBlocking {
        var consulted = false
        val pty = S326DeviceToolsPty()
        deviceChat(
            folder.newFolder(),
            s321ToolFrames(OPEN_TERMINAL, nameArg, "call-headless-open"),
            s321ToolFrames(INSTALL_PACKAGE, deviceArgs("recipe_id", "git"), "call-headless-install"),
            S318LoopFrames.stop(),
            terminal = pty.owner,
            packages = {
                consulted = true
                null
            },
        ).use { fixture ->
            val task = fixture.submit(AutomationSessions.PREFIX + "s326-isolation")
            assertEquals(setOf("builtin-script_add"), fixture.request(0).deviceToolNames())
            assertEquals(JsonValue.text("TOOL_NOT_ADVERTISED"), fixture.request(1).deviceToolResult()["error"])
            assertEquals(JsonValue.text("TOOL_NOT_ADVERTISED"), fixture.request(2).deviceToolResult()["error"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertTrue(fixture.broker.pending().first().isEmpty())
            assertFalse(consulted)
            assertTrue(pty.sessions.value.isEmpty())
        }
    }

    private suspend fun tryScreenAndClose(pty: S326DeviceToolsPty, chat: String) {
        val id = deviceArgs("session_id", pty.id.value)
        deviceChat(
            folder.newFolder(),
            s321ToolFrames(SCREEN_TERMINAL, id, "call-rejected-screen"),
            s321ToolFrames(CLOSE_TERMINAL, id, "call-rejected-close"),
            S318LoopFrames.stop(),
            terminal = pty.owner,
        ).use { fixture ->
            val task = fixture.submit(chat)
            val screen = fixture.ticket(task)
            assertTrue(fixture.broker.decide(screen.address, true))
            assertEquals(JsonValue.text("TARGET_UNAVAILABLE"), fixture.request(1).deviceToolResult()["error"])
            val close = fixture.ticket(task, screen.address)
            assertTrue(checkNotNull(close.reviewText).contains("关闭终端会话 ${pty.id.value}"))
            assertTrue(fixture.broker.decide(close.address, true))
            assertEquals(JsonValue.text("TARGET_UNAVAILABLE"), fixture.request(2).deviceToolResult()["error"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertNotNull(pty.owner.observe(pty.id))
        }
    }

    private fun checkUnregistered(fixture: S326ShellChatFixture, ticket: CapabilityTicket) {
        assertNull(fixture.tools.catalog.lookup(OPEN_TERMINAL))
        val generation = ticket.address.task
        val principal = "chat." + Digests.sha256HexUtf8("${generation.taskId.value}\u0000${generation.generation}")
        val gate = object : ToolExecutionGate {
            override suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult =
                error("unregistered device call reached its gate")
        }
        for (origin in ToolOrigin.entries) {
            val session = ToolSession(ToolCaller(origin, principal), gate, ToolTurnState())
            val call = ToolInvocation("call-unregistered", OPEN_TERMINAL, nameArg)
            assertEquals(ToolPreparation.Rejected("TOOL_NOT_FOUND"), fixture.tools.dispatcher.prepare(session, call))
        }
    }

    private fun assertScreen(data: JsonValue.Object) {
        assertEquals(JsonValue.text("EXITED"), data["phase"])
        assertEquals(JsonValue.integer(37), data["exitCode"])
        assertEquals(JsonValue.bool(true), data["truncated"])
        val text = (data["text"] as JsonValue.Text).value
        assertTrue(text.startsWith("visible-terminal 中\n"))
        assertEquals("x".repeat(96), text.lineSequence().elementAt(1))
        assertFalse(listOf("concealed", "history-only", "right-edge", "bottom-edge").any(text::contains))
    }

    private companion object {
        const val CHAT = "sess_s326_pty"
        const val NAME = "synthetic-pty"
        val nameArg = deviceArgs("session_name", NAME)
    }
}

internal const val OPEN_TERMINAL = "builtin-terminal_session_open"
internal const val SCREEN_TERMINAL = "builtin-terminal_session_screen"
internal const val CLOSE_TERMINAL = "builtin-terminal_session_close"

internal fun deviceArgs(key: String, value: String) = JsonValue.obj(key to JsonValue.text(value))

internal fun JsonValue.Object.deviceTools() = (this["tools"] as JsonValue.Array).values.map {
    (it as JsonValue.Object)["function"] as JsonValue.Object
}

internal fun JsonValue.Object.deviceToolNames() = deviceTools().map { (it["name"] as JsonValue.Text).value }.toSet()

internal fun JsonValue.Object.deviceProperties(tool: String): Set<String> {
    val schema = deviceTools().single { it["name"] == JsonValue.text(tool) }["parameters"] as JsonValue.Object
    assertEquals(JsonValue.bool(false), schema["additionalProperties"])
    return (schema["properties"] as JsonValue.Object).keys().toSet()
}

internal fun JsonValue.Object.deviceToolResult(): JsonValue.Object {
    val last = (this["messages"] as JsonValue.Array).values.last() as JsonValue.Object
    assertEquals(JsonValue.text("tool"), last["role"])
    return JsonValue.parseObject((last["content"] as JsonValue.Text).value)
}

internal fun JsonValue.Object.deviceData() = this["data"] as JsonValue.Object
