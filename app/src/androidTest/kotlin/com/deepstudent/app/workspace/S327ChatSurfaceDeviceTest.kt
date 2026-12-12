package com.deepstudent.app.workspace

import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.deepstudent.design.DstuTheme
import com.deepstudent.features.chat.ui.ChatComposerCommand
import com.deepstudent.features.chat.ui.ChatModelTarget
import com.deepstudent.features.chat.ui.ChatProfileDraft
import com.deepstudent.features.chat.ui.ChatSurface
import com.deepstudent.features.chat.ui.ChatVendorDraft
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** S3.27 fake-port Compose surface: list, input, blocks, approvals and typed contributions. */
class S327ChatSurfaceDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = S327ChatSurfaceTestHost()
    private val fake = S327FakeChatPorts()

    @Before fun startHost() = host.start()

    @After fun closeHost() = host.close()

    private val modelSettingTags = listOf(
        "chat-target-0",
        "chat-target-0-base-url",
        "chat-target-0-provider",
        "chat-target-0-protocol",
        "chat-target-0-auth",
        "chat-target-0-credential",
        "chat-target-0-model",
        "chat-target-0-window",
        "chat-target-0-images",
        "chat-target-0-audio",
        "chat-target-0-tools",
        "chat-target-0-thinking-DEFAULT",
        "chat-target-0-thinking-ENABLED",
        "chat-target-0-thinking-DISABLED",
    )

    @Test fun surfaceRendersBlocksDecidesOnlyThisTaskAndKeepsBuiltInInput() {
        val controller = ChatWorkspaceController(fake.conversations, fake.sessions, fake.approvals)
        controller.startDraftSession()
        controller.ensureTarget()
        controller.updateTarget(0, target())
        controller.contributions.present(ChatComposerCommand("cmd_fail", "失败命令") { error("boom") })
        controller.refreshContributions()
        host.setContent { DstuTheme { Surface { ChatSurface(controller) } } }
        await("chat-surface")
        await("chat-session-sess_existing")
        assertEquals(1, compose.onAllNodesWithTag("chat-session-sess_existing").fetchSemanticsNodes().size)

        compose.onNodeWithTag("chat-prompt").assertIsDisplayed()
        compose.onNodeWithTag("chat-send").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithTag("chat-target-0").fetchSemanticsNodes().size)

        compose.onNodeWithTag("chat-model-settings-toggle").performScrollTo().performClick()
        awaitExpandedModelSettings()
        assertExpandedModelFieldsReachable()
        compose.onNodeWithTag("chat-model-settings-toggle").performScrollTo().performClick()
        assertEquals(0, compose.onAllNodesWithTag("chat-target-0").fetchSemanticsNodes().size)
        compose.onNodeWithTag("chat-prompt").assertIsDisplayed().performTextInput("你好")
        awaitSendControl(controller)
        compose.onNodeWithTag("chat-send").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { fake.submitted.isNotEmpty() }
        assertEquals(1, fake.submitted.size)

        runBlocking { fake.emit("第一版") }
        compose.runOnIdle {
            val projected = controller.state.value.conversation.messages
            assertTrue("the controller must project the readback message: $projected", projected.isNotEmpty())
            assertTrue(projected.any { message -> message.blocks.any { it.id == "blk_content" } })
        }
        val present = listOf("chat-surface", "chat-conversation", "chat-messages", "chat-composer")
            .filter { compose.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("message list subtree missing; present=$present", "chat-messages" in present)
        compose.onNodeWithTag("chat-messages").performScrollToNode(hasTestTag("chat-block-blk_content"))
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat-block-blk_content").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, compose.onAllNodesWithTag("chat-block-blk_content").fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodesWithTag("chat-block-blk_thinking").fetchSemanticsNodes().size)
        assertEquals(1, compose.onAllNodesWithTag("chat-block-blk_tool").fetchSemanticsNodes().size)
        runBlocking { fake.emit("第二版") }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat-block-blk_content").fetchSemanticsNodes().size == 1 }

        // Settle the generation so the composer shows the send control again instead of the stop control.
        runBlocking { fake.emit("完成版", RuntimeState.COMPLETED) }
        compose.waitUntil(15_000) { !controller.state.value.conversation.running }

        assertEquals(1, compose.onAllNodesWithTag("chat-ticket").fetchSemanticsNodes().size)
        compose.onNodeWithTag("chat-approval-allow").performClick()
        compose.waitUntil(15_000) { fake.decided.isNotEmpty() }
        assertEquals(1, fake.decided.size)
        assertEquals(fake.taskId, fake.decided.single().first.task.taskId)

        compose.onNodeWithTag("chat-command-cmd_fail").performClick()
        compose.waitUntil(15_000) { controller.state.value.contributions.errorCode != null }
        assertEquals("CHAT_UI_CONTRIBUTION_FAILED", controller.state.value.contributions.errorCode)
        controller.contributions.remove("cmd_fail")
        controller.refreshContributions()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat-command-cmd_fail").fetchSemanticsNodes().isEmpty() }

        compose.onNodeWithTag("chat-prompt").assertIsDisplayed().performTextInput("再次发送")
        awaitSendControl(controller)
        compose.onNodeWithTag("chat-send").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { fake.submitted.size == 2 }
        assertTrue(fake.submitted.last().models.isNotEmpty())
    }

    /** Every explicit model control stays reachable inside the bounded expanded settings area. */
    private fun assertExpandedModelFieldsReachable() {
        modelSettingTags.drop(1).forEach { tag ->
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }
    }

    private fun awaitSendControl(controller: ChatWorkspaceController) {
        val ready = runCatching {
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("chat-send").fetchSemanticsNodes().isNotEmpty() }
        }.isSuccess
        if (ready) return
        val state = controller.state.value
        val present = listOf("chat-send", "chat-stop", "chat-composer", "chat-prompt")
            .filter { compose.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }
        throw AssertionError(
            "send control missing: running=${state.conversation.running} task=${state.conversation.taskId} " +
                "terminal=${state.conversation.terminal} errorCode=${state.errorCode} present=$present",
        )
    }

    private fun target() = ChatModelTarget(
        ChatVendorDraft(baseUrl = "https://model.example.test/v1"),
        ChatProfileDraft(configId = "cfg_s327", model = "model-a", window = "32768"),
    )

    /** Waits for the expanded panel and fails with the observed toggle semantics and tags. */
    private fun awaitExpandedModelSettings() {
        val expanded = runCatching {
            compose.waitUntil(20_000) {
                compose.onAllNodesWithTag("chat-target-0").fetchSemanticsNodes().isNotEmpty()
            }
        }.isSuccess
        if (expanded) return
        val toggleTextCounts = listOf("展开模型设置", "收起模型设置").associateWith { text ->
            compose.onAllNodesWithText(text).fetchSemanticsNodes().size
        }
        val presentTags = modelSettingTags.filter { tag ->
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
        throw AssertionError(
            "expanded model settings missing after 20_000ms: toggleTextCounts=$toggleTextCounts presentTags=$presentTags",
        )
    }

    private fun await(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
}
