package com.deepstudent.app.workspace

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatBranchIds
import com.deepstudent.features.chat.api.ChatBranchResult
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatConversationOperations
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationOperations
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatGenerationSnapshot
import com.deepstudent.features.chat.api.ChatHistoryView
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.ChatSessionListPort
import com.deepstudent.features.chat.api.ChatSessionPage
import com.deepstudent.features.chat.api.ChatSessionSummary
import com.deepstudent.features.chat.api.ChatVariantDeletion
import com.deepstudent.features.chat.api.MessageLinks
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.features.chat.ui.ChatComposerCommand
import com.deepstudent.features.chat.ui.ChatModelTarget
import com.deepstudent.features.chat.ui.ChatProfileDraft
import com.deepstudent.features.chat.ui.ChatUiErrors
import com.deepstudent.features.chat.ui.ChatVendorDraft
import com.deepstudent.features.chat.ui.ChatWorkspaceController
import com.deepstudent.services.runtime.api.CapabilityAddress
import com.deepstudent.services.runtime.api.CapabilityApprovals
import com.deepstudent.services.runtime.api.CapabilityBinding
import com.deepstudent.services.runtime.api.CapabilityBudget
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.RuntimeRecordKey
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.TaskHandle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** S3.27 pure state domain over fake ports; no Android, storage or network. */
class S327ChatControllerTest {

    @Test fun blankPromptNeverSubmitsAndTwoModelsReachOneRequest() = runBlocking {
        val fake = S327FakePorts()
        val controller = ChatWorkspaceController(fake.conversations, fake.sessions, fake.approvals)
        controller.startDraftSession()
        controller.ensureTarget()
        controller.updateTarget(0, target("model-a"))
        controller.addTarget(target("model-b"))
        controller.updatePrompt("   ")
        controller.send()
        assertEquals(0, fake.submitted.size)
        assertEquals(ChatUiErrors.SEND, controller.state.value.errorCode)
        controller.updatePrompt("你好")
        controller.send()
        assertEquals(1, fake.submitted.size)
        assertEquals(listOf("model-a", "model-b"), fake.submitted.single().models.map { it.modelId })
        assertEquals("", controller.state.value.composer.prompt)
    }

    @Test fun failedSendKeepsTheInputAndTheSessionListStaysBounded() = runBlocking {
        val fake = S327FakePorts(failSubmit = true)
        val controller = ChatWorkspaceController(fake.conversations, fake.sessions, fake.approvals)
        controller.refreshSessions()
        assertEquals(listOf("sess_a"), controller.state.value.list.sessions.map { it.sessionId })
        controller.startDraftSession()
        controller.ensureTarget()
        controller.updateTarget(0, target("model-a"))
        controller.updatePrompt("保留输入")
        controller.send()
        assertEquals(ChatUiErrors.SEND, controller.state.value.errorCode)
        assertEquals("保留输入", controller.state.value.composer.prompt)
        assertEquals(null, controller.state.value.conversation.taskId)
    }

    @Test fun variantRulesFollowTheFrozenContractAndOnlyThisTaskDecides() = runBlocking {
        val fake = S327FakePorts()
        val controller = ChatWorkspaceController(fake.conversations, fake.sessions, fake.approvals)
        controller.openSession("sess_a")
        val messages = controller.state.value.conversation.messages
        val many = messages.single { it.id == "msg_a" }
        assertEquals(listOf(true, false, true), many.variants.map { it.selectable })
        assertEquals(listOf(false, true, true), many.variants.map { it.retryable })
        assertTrue(many.variants.all { it.deletable })
        val single = messages.single { it.id == "msg_b" }
        assertFalse("the last variant cannot be deleted", single.variants.single().deletable)

        val job = launch { controller.observeApprovals(fake.taskId) }
        withTimeout(5_000) { while (controller.state.value.approvals.tickets.isEmpty()) delay(10) }
        val ticket = controller.state.value.approvals.tickets.single()
        assertEquals(fake.taskId, ticket.address.task.taskId)
        controller.decide(ticket.address, true)
        assertEquals(listOf(ticket.address to true), fake.decided)
        job.cancel()
    }

    @Test fun aFailingContributionLeavesTheBuiltInComposerUsable() = runBlocking {
        val fake = S327FakePorts()
        val controller = ChatWorkspaceController(fake.conversations, fake.sessions, fake.approvals)
        controller.startDraftSession()
        controller.ensureTarget()
        controller.updateTarget(0, target("model-a"))
        controller.contributions.present(ChatComposerCommand("cmd_fail", "失败命令") { error("boom") })
        controller.refreshContributions()
        controller.invokeContribution("cmd_fail")
        assertEquals("CHAT_UI_CONTRIBUTION_FAILED", controller.state.value.contributions.errorCode)
        controller.contributions.remove("cmd_fail")
        controller.refreshContributions()
        assertTrue(controller.state.value.contributions.commands.isEmpty())
        controller.updatePrompt("仍可发送")
        controller.send()
        assertEquals(1, fake.submitted.size)
    }

    private fun target(model: String) = ChatModelTarget(
        ChatVendorDraft(baseUrl = "https://model.example.test/v1"),
        ChatProfileDraft(configId = "cfg_$model", model = model, window = "32768"),
    )
}

internal class S327FakePorts(private val failSubmit: Boolean = false) {
    val taskId = TaskId.parse("task_s327_fake")
    val otherTask = TaskId.parse("task_s327_other")
    val submitted = mutableListOf<ChatGenerationRequest>()
    val decided = mutableListOf<Pair<CapabilityAddress, Boolean>>()
    private val pending = MutableStateFlow(listOf(ticket(taskId, "ticket-current"), ticket(otherTask, "ticket-other")))

    val conversations = ChatConversationPorts(S327FakeHistory(), S327FakeGeneration())
    val sessions = object : ChatSessionListPort {
        override suspend fun list(limit: Int, cursor: String?): ChatSessionPage =
            ChatSessionPage(listOf(ChatSessionSummary("sess_a", "会话 A", "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z")), null)
    }
    val approvals = object : CapabilityApprovals {
        override fun pending(): Flow<List<CapabilityTicket>> = pending
        override suspend fun decide(address: CapabilityAddress, allow: Boolean): Boolean {
            decided += address to allow
            pending.value = pending.value.filterNot { it.address == address }
            return true
        }

        override suspend fun revoke(task: RuntimeTaskGeneration): Boolean = true
    }

    private inner class S327FakeHistory : ChatConversationOperations {
        override suspend fun snapshot(sessionId: String): ChatHistoryView? = ChatHistoryView(conversation(sessionId), "a".repeat(64))

        override suspend fun branch(target: ChatMessageTarget) =
            ChatBranchResult("sess_branch", ChatBranchIds(emptyMap(), emptyMap(), emptyMap()))

        override suspend fun selectVariant(target: ChatMessageTarget, variantId: String) = Unit

        override suspend fun deleteVariant(target: ChatMessageTarget, variantId: String) = ChatVariantDeletion(variantId, 1, null)
    }

    private inner class S327FakeGeneration : ChatGenerationOperations {
        override suspend fun submit(request: ChatGenerationRequest): TaskHandle {
            if (failSubmit) error("submit rejected")
            submitted += request
            return TaskHandle(this@S327FakePorts.taskId)
        }

        override fun observe(taskId: TaskId): Flow<ChatGenerationSnapshot> =
            flowOf(ChatGenerationSnapshot(taskId, RuntimeState.COMPLETED, null))

        override suspend fun cancel(taskId: TaskId) = RuntimeCancelResult.Requested(taskId)

        override suspend fun cancelVariant(taskId: TaskId, sessionId: String, variantId: String) = true
    }

    private fun conversation(sessionId: String) = ChatConversation(
        ChatSession(sessionId, "general_chat", "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z"),
        listOf(
            ChatMessage("msg_u", sessionId, "user", listOf("blk_u"), 1),
            ChatMessage(
                "msg_a",
                sessionId,
                "assistant",
                listOf("blk_ok", "blk_err", "blk_cancel"),
                2,
                MessageLinks(activeVariantId = "var_ok"),
                MessagePayload(variants = JsonValue.parse(VARIANTS)),
            ),
            ChatMessage(
                "msg_b",
                sessionId,
                "assistant",
                listOf("blk_only"),
                3,
                MessageLinks(activeVariantId = "var_only"),
                MessagePayload(
                    variants = JsonValue.parse("""[{"id":"var_only","modelId":"m","status":"success","blockIds":["blk_only"]}]"""),
                ),
            ),
        ),
        listOf(
            ChatBlock("blk_u", "msg_u", "content", "success", 0, BlockDetails(content = "问题")),
            ChatBlock("blk_ok", "msg_a", "content", "success", 0, BlockDetails(content = "回答", variantId = "var_ok")),
            ChatBlock("blk_err", "msg_a", "content", "error", 1, BlockDetails(content = "失败", variantId = "var_err")),
            ChatBlock("blk_cancel", "msg_a", "content", "error", 2, BlockDetails(content = "取消", variantId = "var_cancel")),
            ChatBlock("blk_only", "msg_b", "content", "success", 0, BlockDetails(content = "唯一", variantId = "var_only")),
        ),
    )

    private companion object {
        const val VARIANTS = """[
            {"id":"var_ok","modelId":"a","status":"success","blockIds":["blk_ok"]},
            {"id":"var_err","modelId":"b","status":"error","blockIds":["blk_err"]},
            {"id":"var_cancel","modelId":"c","status":"cancelled","blockIds":["blk_cancel"]}
        ]"""

        fun ticket(task: TaskId, id: String) = CapabilityTicket(
            CapabilityAddress(RuntimeTaskGeneration(task, 1), RuntimeRecordKey.parse(id)),
            RuntimeRecordKey.parse("tools.invoke.fixture"),
            CapabilityBinding(
                RuntimeRecordKey.parse("caller.chat.fixture"),
                RuntimeRecordKey.parse("APP"),
                10_000,
                RuntimeRecordKey.parse("resource.fixture"),
                "b".repeat(64),
                CapabilityBudget(1_000, 1_024),
            ),
            Instant.parse("2026-12-10T00:00:00Z"),
        )
    }
}
