package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.MainAutomationBinding
import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.app.runtime.workflow.S325WorkflowFixture
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationOperations
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.TaskHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

/**
 * The graph Agent node on the real workflow engine, real runtime ledger, real SQLite runs and the
 * real production chat generation supplied by [withS323GoalRuntime].
 */
class S325WorkflowAgentNodeTest {
    @Test
    fun agentNodeUsesTheProductionChatAndPersistsItsReply() = runBlocking {
        val root = Files.createTempDirectory("s325-graph-agent").toFile()
        val marker = "LOCAL_GRAPH_AGENT_OK"
        val workflowRoot = Files.createTempDirectory("s325-graph-agent-run").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text(marker)), seedIfEmpty = false) { runtime, peers ->
                val models = s325AutomationModels(workflowRoot.resolve("automation-models/slot.json"))
                models.saveConfirmed(s325ModelDraft())
                val binding = MainAutomationBinding(models)
                S325WorkflowFixture(workflowRoot, binding.workflowAgent).use { fixture ->
                    binding.bind(runtime.ports.generation)
                    val definition = fixture.store.create(WorkflowDraft("图 Agent", "", agentGraph(), true), Instant.now())
                    val created = fixture.runs.run(definition.id, definition.revision)
                    val terminal = withTimeout(30_000) {
                        fixture.controller.observeSnapshots(requireNotNull(created.taskId))
                            .first { it?.state?.terminal == true }
                    }
                    assertEquals(RuntimeState.COMPLETED, terminal!!.state)
                    assertEquals(1, runtime.network.requests)
                    val body = peers.single().captured().body
                    assertTrue(body.contains("合成图 Agent 请求"))
                    assertTrue("graph turns never inherit user conversation", !body.contains("真实用户请求"))

                    val stored = fixture.runs.readRun(created.id)!!
                    assertEquals(WorkflowRunPhase.SUCCESS, stored.phase)
                    val succeeded = stored.nodeStates["agent"] as WorkflowNodeState.Succeeded
                    assertEquals(marker, (succeeded.value as JsonValue.Text).value)
                    val sessionId = runtime.chat.query(
                        "SELECT id FROM chat_v2_sessions WHERE id<>? ORDER BY rowid DESC LIMIT 1",
                        listOf(SqlValue.Text(com.deepstudent.app.runtime.goal.S323_SESSION)),
                    ) { it.text(0) }.single()
                    assertTrue(sessionId.startsWith(AutomationSessions.PREFIX))
                    assertEquals(1L, durableAssistant(runtime.chat, sessionId))
                }
            }
        } finally {
            workflowRoot.deleteRecursively()
            root.deleteRecursively()
        }
    }

    @Test
    fun graphWithoutABoundModelFailsExplicitlyWithoutARequest() = runBlocking {
        val root = Files.createTempDirectory("s325-graph-agent-unbound").toFile()
        val workflowRoot = Files.createTempDirectory("s325-graph-agent-unbound-run").toFile()
        try {
            withS323GoalRuntime(root, listOf(s323Text("不应被请求")), seedIfEmpty = false) { runtime, peers ->
                val models = s325AutomationModels(workflowRoot.resolve("automation-models/slot.json"))
                val binding = MainAutomationBinding(models)
                S325WorkflowFixture(workflowRoot, binding.workflowAgent).use { fixture ->
                    binding.bind(runtime.ports.generation)
                    val definition = fixture.store.create(WorkflowDraft("图 Agent", "", agentGraph(), true), Instant.now())
                    val created = fixture.runs.run(definition.id, definition.revision)
                    val terminal = withTimeout(30_000) {
                        fixture.controller.observeSnapshots(requireNotNull(created.taskId))
                            .first { it?.state?.terminal == true }
                    }
                    assertEquals(RuntimeState.FAILED, terminal!!.state)
                    assertEquals(0, runtime.network.requests)
                    assertEquals(WorkflowRunPhase.FAILED, fixture.runs.readRun(created.id)!!.phase)
                }
            }
        } finally {
            workflowRoot.deleteRecursively()
            root.deleteRecursively()
        }
    }

    private fun agentGraph(): WorkflowGraph = WorkflowGraph(
        nodes = listOf(
            WorkflowNode("manual", "manual", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
            WorkflowNode(
                "agent",
                "agent",
                WorkflowAction.Agent(WorkflowValue.Literal(JsonValue.text("合成图 Agent 请求"))),
            ),
        ),
        edges = listOf(WorkflowEdge("manual", "agent")),
    )
}

/** The durable submit handoff window: the ledger accepted the task, the caller never received it. */
class S325AutomationAgentHandoffTest {
    @Test
    fun cancellingDuringTheSubmitHandoffStillCancelsTheAcceptedChatTask() = runBlocking {
        val root = Files.createTempDirectory("s325-agent-handoff").toFile()
        val accepted = CompletableDeferred<TaskHandle>()
        val release = CompletableDeferred<Unit>()
        val enteredBeforeResponse = CompletableDeferred<Unit>()
        try {
            val delta = """{"choices":[{"delta":{"content":"part"},"finish_reason":null}]}"""
            val replies = listOf(com.deepstudent.app.runtime.ProviderReplayReply.sse(listOf(delta), keepOpen = true))
            withS323GoalRuntime(root, replies, beforeProviderResponse = { enteredBeforeResponse.complete(Unit) }) { fixture, peers ->
                val holding = object : ChatGenerationOperations by fixture.ports.generation {
                    override suspend fun submit(request: ChatGenerationRequest): TaskHandle {
                        val handle = fixture.ports.generation.submit(request)
                        accepted.complete(handle)
                        release.await()
                        return handle
                    }
                }
                val agent = async {
                    runCatching { MainAutomationAgent(holding).run(s325Request("交接窗", runId = "run_window", timeoutSeconds = 120)) }
                }
                val handle = withTimeout(30_000) { accepted.await() }
                withTimeout(30_000) { enteredBeforeResponse.await() }
                // Only the parent is cancelled: the wrapper never returned the handle, so nothing else may
                // touch the accepted chat task. The release barrier then lets submit hand the handle over.
                agent.cancel()
                release.complete(Unit)
                assertTrue("the parent agent must not complete normally", runCatching { agent.await() }.isFailure)
                val state = withTimeout(30_000) {
                    while (true) {
                        val snapshot = fixture.controller.snapshot(handle.taskId)
                        if (snapshot?.state?.terminal == true) return@withTimeout snapshot.state
                        delay(20)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("unreachable")
                }
                assertEquals("failure=${fixture.generationFailureCode}", RuntimeState.CANCELLED, state)
                withTimeout(30_000) { while (!peers.single().disconnected()) delay(20) }
                assertNull(fixture.controller.snapshot(handle.taskId)?.ownership?.ownerId)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
