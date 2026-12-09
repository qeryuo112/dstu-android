package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.runtime.tools.S318LoopFrames
import com.deepstudent.app.runtime.tools.s321ToolFrames
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.execution.api.ExecutionOutput
import com.deepstudent.services.execution.api.ShellBudget
import com.deepstudent.services.execution.api.ShellReceipt
import com.deepstudent.services.execution.api.ShellResult
import com.deepstudent.services.execution.api.ShellScope
import com.deepstudent.services.execution.api.ShellTarget
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolExecutionGate
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTurnState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class S326ShellChatTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun scopedApprovalReturnsNonzeroReceiptAndTaintsTheNextApproval(): Unit = runBlocking {
        val linux = S326ReplayShell(LINUX)
        val shizuku = S326ReplayShell(SHIZUKU, AUTHORITY)
        S326ShellChatFixture(
            folder.newFolder(),
            mapOf(ShellTarget.LINUX to linux, ShellTarget.SHIZUKU to shizuku),
            s321ToolFrames(S326_LINUX, command, "call-s326-linux"),
            s321ToolFrames(S326_SHIZUKU, command, "call-s326-shizuku"),
            S318LoopFrames.stop(),
        ).use { fixture ->
            val task = fixture.submit()
            assertEquals(setOf(ADD, S326_LINUX, S326_SHIZUKU), fixture.request(0).toolNames())
            assertTrue(fixture.request(0)["messages"].toString().contains("Synthetic project instructions"))
            assertNull(fixture.tools.catalog.lookup(S326_LINUX))
            val first = fixture.ticket(task)
            assertEquals(RuntimeState.WAITING_APPROVAL, fixture.controller.snapshot(task)?.state)
            assertEquals(0, linux.runs.get())
            assertEquals(0, shizuku.runs.get())
            assertEquals("LINUX", first.binding.target.value)
            assertEquals(0, first.binding.uid)
            assertEquals(ShellBudget.DURATION_MILLIS, first.binding.budget.durationMillis)
            assertTrue(first.binding.budget.outputBytes in (6 * ShellBudget.TOTAL_BYTES + 1)..ToolBinding.MAX_OUTPUT_BYTES)
            val review = checkNotNull(first.reviewText)
            assertTrue(review.contains("UID 0"))
            assertTrue(review.contains("Android owner UID $S326_OWNER_UID"))
            assertTrue(review.contains("/root"))
            assertTrue(review.contains("不是沙箱"))
            assertTrue(review.endsWith(S326_COMMAND))
            assertNull(fixture.ledger.pendingCapabilities().single().reviewText)
            val other = unauthorizedSession(ToolOrigin.CHAT, first.address.task.generation, task.value)
            val script = unauthorizedSession(ToolOrigin.SCRIPT, first.address.task.generation, task.value)
            for (session in listOf(other, script)) {
                val invocation = ToolInvocation("call-s326-linux", S326_LINUX, command)
                assertEquals(ToolPreparation.Rejected("TOOL_NOT_FOUND"), fixture.tools.dispatcher.prepare(session, invocation))
            }
            assertTrue(fixture.broker.decide(first.address, true))

            val next = fixture.ticket(task, first.address)
            assertEquals(1, linux.runs.get())
            assertEquals(0, shizuku.runs.get())
            val reply = fixture.request(1).toolResult()
            assertEquals(JsonValue.text("external"), reply["provenance"])
            val result = reply["data"] as JsonValue.Object
            assertEquals(JsonValue.text("LINUX"), result["target"])
            assertEquals(JsonValue.integer(0), result["expectedUid"])
            assertEquals(JsonValue.integer(0), result["observedUid"])
            assertEquals(JsonValue.integer(S326_OWNER_UID.toLong()), result["ownerUid"])
            assertEquals(JsonValue.integer(7), result["exitCode"])
            assertEquals(JsonValue.integer(4), result["durationMillis"])
            assertEquals(JsonValue.text("exited_nonzero"), result["status"])
            assertEquals(JsonValue.text("s326"), result["stdout"])
            assertEquals(JsonValue.text(""), result["stderr"])
            assertEquals(JsonValue.bool(false), result["stdoutTruncated"])
            assertEquals(JsonValue.bool(false), result["stderrTruncated"])
            assertTrue(next.operation.value.startsWith("tools.external_reapproval."))
            assertEquals("SHIZUKU", next.binding.target.value)
            assertEquals(2000, next.binding.uid)
            assertTrue(checkNotNull(next.reviewText).endsWith(S326_COMMAND))
            assertFalse(next.reviewText.orEmpty().contains(AUTHORITY))
            assertFalse(next.binding.resource.value.contains(AUTHORITY))
            assertTrue(fixture.broker.decide(next.address, false))
            assertEquals(JsonValue.text("DENIED"), fixture.request(2).toolResult()["error"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertEquals(0, shizuku.runs.get())
            assertEquals(2, fixture.toolBlocks().size)
            val approvals = fixture.ledger.approvals(first.address.task, null, 10)
            assertEquals(setOf(RuntimeApprovalState.APPROVED, RuntimeApprovalState.DENIED), approvals.map { it.state }.toSet())
            val events = fixture.logger.records.filter { it.event in setOf("tools.scoped.approval", "tools.shell") }
            assertTrue(events.any { it.taskId == task && it.fields["result"] == JsonValue.text("EXIT_NONZERO") })
            assertTrue(events.any { it.taskId == task && it.fields["result"] == JsonValue.text("DENIED") })
            assertTrue(events.none { it.fields.canonical().contains(S326_COMMAND) || it.fields.canonical().contains(AUTHORITY) })
            val denial = AndroidOperationLogger.logcatMessage(events.single { it.fields["result"] == JsonValue.text("DENIED") })
            assertTrue(denial.contains("taskId=${task.value}") && denial.contains("target=SHIZUKU uid=2000"))
            assertTrue(denial.contains("phase=approval") && denial.contains("result=DENIED"))
            assertFalse(denial.contains(S326_COMMAND) || denial.contains(AUTHORITY))
        }
    }

    @Test fun shizukuApprovalUsesCurrentTaskAndOnlyTheShizukuAdapter(): Unit = runBlocking {
        val linux = S326ReplayShell(LINUX)
        val app = S326ReplayShell(ShellScope(ShellTarget.APP, S326_OWNER_UID, "app.s326", "app-terminal"))
        val shizuku = S326ReplayShell(SHIZUKU, AUTHORITY) {
            ShellResult.Exited(ShellReceipt(it.uid, 7, ExecutionOutput("s326", "synthetic-shizuku-stderr", false, false), 11))
        }
        S326ShellChatFixture(
            folder.newFolder(),
            mapOf(ShellTarget.APP to app, ShellTarget.LINUX to linux, ShellTarget.SHIZUKU to shizuku),
            s321ToolFrames(S326_SHIZUKU, command, "call-s326-shizuku"),
            S318LoopFrames.stop(),
        ).use { fixture ->
            val task = fixture.submit()
            assertEquals(setOf(ADD, S326_LINUX, S326_SHIZUKU), fixture.request(0).toolNames())
            val ticket = fixture.ticket(task)
            val waiting = checkNotNull(fixture.controller.snapshot(task))
            assertEquals(RuntimeState.WAITING_APPROVAL, waiting.state)
            val owner = RuntimeTaskGeneration(task, waiting.ownership.generation)
            assertEquals(owner, ticket.address.task)
            assertEquals("SHIZUKU", ticket.binding.target.value)
            assertEquals(2000, ticket.binding.uid)
            val otherTask = owner.copy(taskId = TaskId.parse("s326-unrelated-task"))
            assertFalse(fixture.broker.decide(ticket.address.copy(task = otherTask), true))
            assertFalse(fixture.broker.decide(ticket.address.copy(task = owner.copy(generation = owner.generation + 1)), true))
            assertEquals(listOf(0, 0, 0), listOf(shizuku.runs.get(), linux.runs.get(), app.runs.get()))
            assertTrue(fixture.broker.decide(ticket.address, true))

            val result = fixture.request(1).toolResult()
            assertEquals(JsonValue.text("external"), result["provenance"])
            assertEquals(shizukuReceipt(), result["data"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertEquals(listOf(1, 0, 0), listOf(shizuku.runs.get(), linux.runs.get(), app.runs.get()))
            assertEquals(RuntimeApprovalState.APPROVED, fixture.ledger.approvals(owner, null, 10).single().state)
            assertEquals(result, fixture.toolBlocks().single().details.toolOutput)
            val execution = AndroidOperationLogger.logcatMessage(fixture.logger.records.single { it.event == "tools.shell" })
            assertTrue(execution.contains("taskId=${task.value}") && execution.contains("target=SHIZUKU uid=2000"))
            assertTrue(execution.contains("phase=execute") && execution.contains("result=EXIT_NONZERO"))
            assertFalse(execution.contains(S326_COMMAND) || execution.contains("synthetic-shizuku-stderr"))
        }
    }

    private fun shizukuReceipt() = JsonValue.Object.Builder()
        .put("target", "SHIZUKU")
        .put("expectedUid", 2000)
        .put("observedUid", 2000)
        .putNull("ownerUid")
        .put("exitCode", 7)
        .put("status", "exited_nonzero")
        .put("durationMillis", 11)
        .put("stdout", "s326")
        .put("stderr", "synthetic-shizuku-stderr")
        .put("stdoutTruncated", false)
        .put("stderrTruncated", false)
        .build()

    @Test fun approvedShizukuWithReplacedConnectionAtSameUidDoesNotRun(): Unit = runBlocking {
        rejectChangedScope(S326_SHIZUKU, SHIZUKU) { version = "s326-platform-connection-replaced" }
    }

    @Test fun approvedLinuxAfterRootfsChangeDoesNotRun(): Unit = runBlocking {
        rejectChangedScope(S326_LINUX, LINUX) { scope = scope.copy(resource = "linux.rootfs-new") }
    }

    @Test fun approvedShizukuAfterUidChangeDoesNotRun(): Unit = runBlocking {
        rejectChangedScope(S326_SHIZUKU, SHIZUKU) { scope = scope.copy(uid = 0) }
    }

    @Test fun extraTargetFieldDoesNotReachApprovalAndRootIsNotAdvertised(): Unit = runBlocking {
        val linux = S326ReplayShell(LINUX)
        val root = S326ReplayShell(ShellScope(ShellTarget.ROOT, 0, "synthetic.root", "/"))
        val bad = JsonValue.Object.from(command.asMap() + ("target" to JsonValue.text("ROOT")))
        S326ShellChatFixture(
            folder.newFolder(),
            mapOf(ShellTarget.LINUX to linux, ShellTarget.ROOT to root),
            s321ToolFrames(S326_LINUX, bad),
            S318LoopFrames.stop(),
        ).use { fixture ->
            val task = fixture.submit()
            assertEquals(setOf(ADD, S326_LINUX), fixture.request(0).toolNames())
            assertEquals(JsonValue.text("ARGUMENTS_INVALID"), fixture.request(1).toolResult()["error"])
            val finished = fixture.terminal(task)
            assertEquals(RuntimeState.COMPLETED, finished.state)
            assertTrue(fixture.broker.pending().first().isEmpty())
            assertTrue(
                fixture.ledger.approvals(
                    com.deepstudent.services.runtime.api.RuntimeTaskGeneration(task, finished.ownership.generation),
                    null,
                    10,
                ).isEmpty(),
            )
            assertEquals(0, linux.runs.get())
            assertEquals(0, root.runs.get())
        }
    }

    @Test fun cancellingPendingShellTicketMakesItUnusable(): Unit = runBlocking {
        val linux = S326ReplayShell(LINUX)
        S326ShellChatFixture(folder.newFolder(), mapOf(ShellTarget.LINUX to linux), s321ToolFrames(S326_LINUX, command)).use { fixture ->
            val task = fixture.submit()
            val ticket = fixture.ticket(task)
            fixture.cancel(task)
            assertEquals(RuntimeState.CANCELLED, fixture.terminal(task).state)
            assertFalse(fixture.broker.decide(ticket.address, true))
            assertEquals(0, linux.runs.get())
            assertEquals(1, fixture.attempts)
            assertEquals(RuntimeApprovalState.CANCELLED, fixture.ledger.approvals(ticket.address.task, null, 10).single().state)
        }
    }

    @Test fun revokingRunningShellCancelsItsWaitAndDoesNotPublishOutput(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val linux = S326ReplayShell(LINUX) {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cleaned.complete(Unit)
            }
        }
        S326ShellChatFixture(folder.newFolder(), mapOf(ShellTarget.LINUX to linux), s321ToolFrames(S326_LINUX, command)).use { fixture ->
            val task = fixture.submit()
            val ticket = fixture.ticket(task)
            assertTrue(fixture.broker.decide(ticket.address, true))
            withTimeout(5_000) { started.await() }
            assertTrue(fixture.broker.revoke(ticket.address.task))
            withTimeout(5_000) { cleaned.await() }
            assertTrue(fixture.terminal(task).state.terminal)
            assertEquals(1, linux.runs.get())
            assertEquals(1, fixture.attempts)
            assertTrue(fixture.toolBlocks().isEmpty())
        }
    }

    private suspend fun rejectChangedScope(name: String, scope: ShellScope, replace: S326ReplayShell.() -> Unit) {
        val route = S326ReplayShell(scope, AUTHORITY)
        S326ShellChatFixture(
            folder.newFolder(),
            mapOf(scope.target to route),
            s321ToolFrames(name, command),
            S318LoopFrames.stop(),
        ).use { fixture ->
            val task = fixture.submit()
            assertEquals(setOf(ADD, name), fixture.request(0).toolNames())
            val ticket = fixture.ticket(task)
            assertEquals(scope.uid, ticket.binding.uid)
            assertEquals(0, route.runs.get())
            route.replace()
            assertTrue(fixture.broker.decide(ticket.address, true))
            assertEquals(JsonValue.text("BINDING_CHANGED"), fixture.request(1).toolResult()["error"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertEquals(0, route.runs.get())
            assertEquals(1, fixture.ledger.approvals(ticket.address.task, null, 10).size)
        }
    }

    private fun JsonValue.Object.toolNames(): Set<String> = (this["tools"] as JsonValue.Array).values.map { spec ->
        val function = (spec as JsonValue.Object)["function"] as JsonValue.Object
        (function["name"] as JsonValue.Text).value
    }.toSet()

    private fun JsonValue.Object.toolResult(): JsonValue.Object {
        val last = (this["messages"] as JsonValue.Array).values.last() as JsonValue.Object
        assertEquals(JsonValue.text("tool"), last["role"])
        return JsonValue.parseObject((last["content"] as JsonValue.Text).value)
    }

    private fun unauthorizedSession(origin: ToolOrigin, generation: Long, task: String) = ToolSession(
        ToolCaller(origin, "chat." + Digests.sha256HexUtf8("$task\u0000$generation")),
        object : ToolExecutionGate {
            override suspend fun authorize(
                approval: com.deepstudent.services.tools.api.ToolApproval,
                run: suspend () -> ToolDispatchResult,
            ): ToolDispatchResult = error("an unrelated session may not reach approval")
        },
        ToolTurnState(),
    )

    private companion object {
        const val ADD = "builtin-script_add"
        const val AUTHORITY = "s326-platform-connection-only"
        val LINUX = ShellScope(ShellTarget.LINUX, 0, "linux.rootfs-old", "/root", S326_OWNER_UID)
        val SHIZUKU = ShellScope(ShellTarget.SHIZUKU, 2000, "shizuku.uid2000", "/data/local/tmp")
        val command = JsonValue.obj("command" to JsonValue.text(S326_COMMAND))
    }
}
