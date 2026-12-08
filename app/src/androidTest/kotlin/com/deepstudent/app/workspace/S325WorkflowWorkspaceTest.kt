package com.deepstudent.app.workspace

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.MainActivity
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowNodeState
import com.deepstudent.features.workflow.api.WorkflowRunPhase
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.UUID

/**
 * Real App instrumentation: real MainActivity, real workspace graph, real SQLite + Broker.
 * Approval always goes through the visible capability panel button, never a direct broker call.
 */
class S325WorkflowWorkspaceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun saveRunApproveAndReopenFromActualWorkspace() = runBlocking {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        val app = context.applicationContext as DstuApplication
        val resources = app.runtime()
        val fixtureId = "s325" + UUID.randomUUID().toString().take(8)
        val graphName = "S325 $fixtureId"

        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            waitForTag("workspace-open-workflows")
            compose.onNodeWithTag("workspace-open-workflows").performClick()
            waitForTag("workspace-tab-workflows")
            compose.onNodeWithTag("workspace-tab-workflows").performClick()
            waitForTag("new")
            compose.onNodeWithTag("new").performClick()
            compose.onNodeWithTag("name").performTextInput(graphName)
            activity.onActivity { host ->
                WindowCompat.getInsetsController(host.window, host.window.decorView).hide(WindowInsetsCompat.Type.ime())
            }
            clickInEditor("add-node")
            waitForTag("node-confirm")
            compose.onNodeWithTag("node-type").performClick()
            waitForTag("node-type-tool")
            compose.onNodeWithTag("node-type-tool").performClick()
            compose.onNodeWithTag("node-tool").performClick()
            waitForTag("node-tool-builtin-script_add")
            compose.onNodeWithTag("node-tool-builtin-script_add").performClick()
            compose.onNodeWithTag("node-add-arg").performClick()
            compose.onNodeWithTag("node-arg-key-0").performTextReplacement("a")
            compose.onNodeWithTag("node-arg-0").performTextInput("2")
            compose.onNodeWithTag("node-add-arg").performClick()
            compose.onNodeWithTag("node-arg-key-1").performTextReplacement("b")
            compose.onNodeWithTag("node-arg-1").performTextInput("3")
            compose.onNodeWithTag("node-confirm").performClick()
            clickInEditor("from")
            waitForTag("from-item-0")
            compose.onNodeWithTag("from-item-0").performClick()
            clickInEditor("to")
            waitForTag("to-item-1")
            compose.onNodeWithTag("to-item-1").performClick()
            clickInEditor("add-edge")
            clickInEditor("workflow-enabled")
            clickInEditor("save")

            val definition = awaitValue("persisted graph after Save") {
                resources.workflows.definitions.list().singleOrNull { it.draft.name == graphName }
            }
            val graph = definition.draft.graph
            val trigger = graph.nodes.single { it.action == WorkflowAction.Trigger(WorkflowTrigger.MANUAL) }
            val toolNode = graph.nodes.single { it.action is WorkflowAction.Tool }
            val tool = toolNode.action as WorkflowAction.Tool
            assertEquals("builtin-script_add", tool.name)
            assertEquals(
                mapOf("a" to WorkflowValue.Literal(JsonValue.integer(2)), "b" to WorkflowValue.Literal(JsonValue.integer(3))),
                tool.arguments,
            )
            assertEquals(listOf(WorkflowEdge(trigger.id, toolNode.id)), graph.edges)
            assertTrue(definition.draft.enabled)

            clickInEditor("close-editor")
            openEditor(definition.id)
            clickRun()
            val runId = awaitValue("durable run after Run") { resources.workflows.history(definition.id).singleOrNull()?.id }
            val waiting = withTimeout(20_000) {
                requireNotNull(resources.workflows.observe(runId).first { it?.phase == WorkflowRunPhase.WAITING_APPROVAL })
            }
            assertTrue(waiting.nodeStates[toolNode.id] is WorkflowNodeState.Running)
            val taskId = requireNotNull(waiting.taskId)
            withTimeout(10_000) { resources.capabilities.pending().first { tickets -> tickets.any { it.address.task.taskId == taskId } } }

            clickInEditor("workflow-open-approvals")
            waitForTag("capability-allow")
            compose.onNodeWithTag("capability-allow").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithTag("workspace-tab-workflows").performClick()
            val success = withTimeout(20_000) {
                resources.workflows.observe(runId).first { it?.phase == WorkflowRunPhase.SUCCESS }
            }
            val expected = JsonValue.obj("sum" to JsonValue.integer(5))
            assertEquals(expected, (requireNotNull(success).nodeStates.getValue(toolNode.id) as WorkflowNodeState.Succeeded).value)
            activity.recreate()
            openWorkspace()
            openEditor(definition.id)
            waitForTag("history-$runId")
            waitForTag("run-node-${toolNode.id}")
            compose.onNodeWithTag("run-node-${toolNode.id}").assertTextContains(expected.literal(), substring = true)
            assertEquals(runId, resources.workflows.history(definition.id).single().id)
            assertEquals(definition, resources.workflows.definitions.get(definition.id))
        }
    }

    @Test
    fun realCancelWhileWaitingApprovalLeavesSingleCancelledReceipt() = runBlocking {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        val app = context.applicationContext as DstuApplication
        val resources = app.runtime()
        val fixtureId = "s325cancel" + UUID.randomUUID().toString().take(8)
        val definition = resources.workflows.definitions.create(
            WorkflowDraft(
                "S325 $fixtureId",
                "",
                WorkflowGraph(
                    nodes = listOf(
                        WorkflowNode("manual", "manual", WorkflowAction.Trigger(WorkflowTrigger.MANUAL)),
                        WorkflowNode(
                            "add",
                            "add",
                            WorkflowAction.Tool(
                                "builtin-script_add",
                                mapOf(
                                    "a" to WorkflowValue.Literal(JsonValue.integer(2)),
                                    "b" to WorkflowValue.Literal(JsonValue.integer(3)),
                                ),
                            ),
                        ),
                        WorkflowNode(
                            "echo",
                            "echo",
                            WorkflowAction.Tool("builtin-script_echo", mapOf("value" to WorkflowValue.NodeOutput("add"))),
                        ),
                    ),
                    edges = listOf(WorkflowEdge("manual", "add"), WorkflowEdge("add", "echo")),
                ),
                true,
            ),
            Instant.now(),
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            openWorkspace()
            openEditor(definition.id)
            clickRun()
            val runId = awaitValue("durable run after Run") { resources.workflows.history(definition.id).singleOrNull()?.id }
            val waiting = withTimeout(20_000) {
                requireNotNull(resources.workflows.observe(runId).first { it?.phase == WorkflowRunPhase.WAITING_APPROVAL })
            }
            val taskId = requireNotNull(waiting.taskId)
            val ticket = withTimeout(10_000) {
                resources.capabilities.pending().first { rows -> rows.any { it.address.task.taskId == taskId } }
                    .single { it.address.task.taskId == taskId }
            }
            compose.onNodeWithTag("workspace-close-workflows").performClick()
            openWorkspace()
            openEditor(definition.id)
            waitForTag("workflow-cancel")
            assertTrue(resources.capabilities.pending().first().any { it.address == ticket.address })
            clickInEditor("workflow-cancel")
            val cancelled = withTimeout(20_000) {
                requireNotNull(resources.workflows.observe(runId).first { it?.phase == WorkflowRunPhase.CANCELLED })
            }
            withTimeout(10_000) { resources.capabilities.pending().first { rows -> rows.none { it.address == ticket.address } } }
            assertEquals(taskId, cancelled.taskId)
            assertTrue(cancelled.nodeStates["echo"] == null)
            assertEquals(cancelled, resources.workflows.history(definition.id).single())
        }
    }

    private suspend fun <T : Any> awaitValue(label: String, probe: suspend () -> T?): T = withTimeoutOrNull(10_000) {
        var value = probe()
        while (value == null) {
            delay(25)
            value = probe()
        }
        value
    } ?: error("Timed out waiting for $label (editor error=${hasTag("error")}, run error=${hasTag("run-error")})")

    private fun hasTag(tag: String): Boolean =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun clickInEditor(tag: String) {
        compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed().performClick()
    }

    private fun openWorkspace() {
        waitForTag("workspace-open-workflows")
        val existing = compose.onAllNodesWithTag("workspace-tab-workflows").fetchSemanticsNodes(atLeastOneRootRequired = false)
        if (existing.isEmpty()) compose.onNodeWithTag("workspace-open-workflows").performClick()
        waitForTag("workspace-tab-workflows")
        compose.onNodeWithTag("workspace-tab-workflows").performClick()
    }

    private fun openEditor(id: String) {
        waitForTag("open-$id")
        clickInEditor("open-$id")
        waitForTag("editor-id")
    }

    private fun clickRun() {
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("workflow-run") and isEnabled()).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        clickInEditor("workflow-run")
    }

    private fun waitForTag(tag: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }
}
