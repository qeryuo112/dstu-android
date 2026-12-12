package com.deepstudent.app.workspace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.editor.EditorTestHost
import com.deepstudent.app.runtime.tools.S318FormalUsage
import com.deepstudent.app.runtime.tools.S318LoopFrames
import com.deepstudent.app.runtime.tools.awaitS318Response
import com.deepstudent.app.runtime.tools.s318Request
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.app.runtime.tools.s318WithUsage
import com.deepstudent.app.runtime.tools.withS318FormalChat
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * S3.27 formal approval path over the real conversation ports and the S318 fixture-only
 * `builtin-script_add` tool. No real shell, device grant or user network is involved.
 */
@RunWith(AndroidJUnit4::class)
class S327FormalChatApprovalDeviceTest {
    private lateinit var app: DstuApplication

    @Before fun requireIsolatedApp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.deepstudent.app.s2device", target.packageName)
        app = DstuApplication.from(target)
        assertEquals("com.deepstudent.app.s2device", app.packageName)
    }

    @Test fun oneApprovalRunsTheFixtureToolAndSurvivesActivityRecreate() = runBlocking {
        withS318FormalChat(app) {
            val allowFinal = responseGate()
            val peer =
                peer({
                    s318Sse(s318WithUsage(singleCall(), 6, 2))
                }, { allowFinal.awaitS318Response(s318WithUsage(S318LoopFrames.stop(), 10, 3)) })
            val model = model(peer)
            submit(model)
            peer.s318Request(model)
            val pending = ticket()
            assertTrue("no tool may run before approval", committedToolIds().isEmpty())
            assertEquals(listOf(pending.address), pendingAddresses())

            recreateMainActivity()
            assertEquals("the same ticket stays visible after recreate", listOf(pending.address), pendingAddresses())
            assertEquals(RuntimeState.WAITING_APPROVAL, app.runtime().controller.snapshot(pending.address.task.taskId)?.state)

            assertTrue(approve(pending))
            peer.s318Request(model)
            allowFinal.countDown()
            val owner = await(RuntimeState.COMPLETED)
            assertApprovalRows(owner, pending to RuntimeApprovalState.APPROVED)
            val stored = history()
            val assistant = stored.messages.single { it.role == "assistant" }
            val blocks = stored.blocks.filter { it.messageId == assistant.id }
            assertEquals(listOf("content", "mcp_tool", "content"), blocks.map { it.type })
            assertEquals(listOf(TOOL), blocks.filter { it.type == "mcp_tool" }.mapNotNull { it.details.toolName })
            assertEquals(1, blocks.count { it.type == "mcp_tool" })
            assertEquals(listOf(S318FormalUsage(16, 5, 21, "api", "success")), receipts())
            assertEquals(listOf("success"), factStates(owner))
            assertEquals(2, peer.requestCount)
        }
    }

    @Test fun deniedApprovalHasNoToolSideEffect() = runBlocking {
        withS318FormalChat(app) {
            // The frozen loop materializes the denied result and may continue; the second round is a
            // deterministic stop with no further tool declaration, so nothing new can be authorized.
            val peer = peer(
                { s318Sse(s318WithUsage(singleCall(), 6, 2)) },
                { s318Sse(s318WithUsage(S318LoopFrames.stop(), 10, 3)) },
            )
            val model = model(peer)
            submit(model)
            peer.s318Request(model)
            val pending = ticket()
            assertTrue(deny(pending))
            val owner = awaitTerminal(pending.address.task)
            assertApprovalRows(owner, pending to RuntimeApprovalState.DENIED)
            assertTrue("a denied call must never be authorized", authorizedIds(owner).isEmpty())
            assertTrue(pendingAddresses().isEmpty())
            val stored = history()
            assertTrue(
                "a denied call must not persist a successful tool result",
                stored.blocks.none { it.type == "mcp_tool" && it.status == "success" },
            )
            assertTrue(
                "a continuation after the denied result must not declare another tool call",
                stored.blocks.count { it.type == "mcp_tool" } <= 1,
            )
        }
    }

    @Test fun cancelBeforeApprovalStopsExecutionAndContinuation() = runBlocking {
        withS318FormalChat(app) {
            val peer = peer({ s318Sse(s318WithUsage(singleCall(), 6, 2)) })
            val model = model(peer)
            submit(model)
            peer.s318Request(model)
            val pending = ticket()
            assertTrue(committedToolIds().isEmpty())
            cancel()
            val owner = await(RuntimeState.CANCELLED)
            assertApprovalRows(owner, pending to RuntimeApprovalState.CANCELLED)
            assertTrue(pendingAddresses().isEmpty())
            assertFalse("a cancelled ticket must not stay decidable", approve(pending))
            assertTrue(authorizedIds(owner).isEmpty())
            assertTrue(committedToolIds().isEmpty())
            assertEquals(1, peer.requestCount)
        }
    }

    /** A real Activity recreate through the shell-started host; instrumentation START is unavailable here. */
    private fun recreateMainActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val host = EditorTestHost()
        try {
            host.start()
            instrumentation.runOnMainSync { host.activity.recreate() }
            instrumentation.waitForIdleSync()
        } finally {
            host.close()
        }
    }

    private suspend fun awaitTerminal(task: RuntimeTaskGeneration): RuntimeTaskGeneration = withTimeout(60_000) {
        var snapshot = app.runtime().controller.snapshot(task.taskId)
        while (snapshot?.state?.terminal != true) {
            delay(50)
            snapshot = app.runtime().controller.snapshot(task.taskId)
        }
        RuntimeTaskGeneration(task.taskId, checkNotNull(snapshot).ownership.generation)
    }

    private companion object {
        const val TOOL = "builtin-script_add"

        fun singleCall() = listOf(
            """{"choices":[{"delta":{"content":"adding"}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-A","type":"function","function":{"name":"$TOOL","arguments":"{\"a\":1,\"b\":2}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )
    }
}
