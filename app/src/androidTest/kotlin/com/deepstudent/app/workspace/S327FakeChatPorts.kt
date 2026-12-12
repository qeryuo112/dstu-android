package com.deepstudent.app.workspace

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatBranchIds
import com.deepstudent.features.chat.api.ChatBranchResult
import com.deepstudent.features.chat.api.ChatConversationOperations
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatGenerationOperations
import com.deepstudent.features.chat.api.ChatGenerationReadback
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatGenerationSnapshot
import com.deepstudent.features.chat.api.ChatHistoryView
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.ChatSessionListPort
import com.deepstudent.features.chat.api.ChatSessionPage
import com.deepstudent.features.chat.api.ChatSessionSummary
import com.deepstudent.features.chat.api.ChatVariantDeletion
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.Instant

/** Instrument-side fake ports for the S3.27 surface test; no storage, network or runtime. */
internal class S327FakeChatPorts {
    val taskId = TaskId.parse("task_s327_fake")
    val otherTask = TaskId.parse("task_s327_other")
    val submitted = mutableListOf<ChatGenerationRequest>()
    val decided = mutableListOf<Pair<CapabilityAddress, Boolean>>()
    val stream = MutableSharedFlow<ChatGenerationSnapshot>(replay = 1, extraBufferCapacity = 8)
    private val pending = MutableStateFlow(listOf(ticket(taskId, "ticket-current"), ticket(otherTask, "ticket-other")))

    val conversations = ChatConversationPorts(History(), Generation())
    val sessions = object : ChatSessionListPort {
        override suspend fun list(limit: Int, cursor: String?): ChatSessionPage =
            ChatSessionPage(listOf(ChatSessionSummary("sess_existing", "已有会话", "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z")), null)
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

    suspend fun emit(text: String, state: RuntimeState = RuntimeState.RUNNING) {
        val sessionId = submitted.lastOrNull()?.sessionId ?: "sess_s327_fake"
        val assistant = ChatMessage("msg_assistant", sessionId, "assistant", listOf("blk_content", "blk_thinking", "blk_tool"), 2)
        val blocks = listOf(
            ChatBlock("blk_content", "msg_assistant", "content", "success", 0, BlockDetails(content = text)),
            ChatBlock("blk_thinking", "msg_assistant", "thinking", "success", 1, BlockDetails(content = "推理过程")),
            ChatBlock(
                "blk_tool",
                "msg_assistant",
                "mcp_tool",
                "success",
                2,
                BlockDetails(toolName = "fixture_read", toolOutput = JsonValue.parse("""{"ok":true}""")),
            ),
        )
        stream.emit(ChatGenerationSnapshot(taskId, state, ChatGenerationReadback(sessionId, assistant, blocks)))
    }

    private class History : ChatConversationOperations {
        override suspend fun snapshot(sessionId: String): ChatHistoryView? = null
        override suspend fun branch(target: ChatMessageTarget) =
            ChatBranchResult("sess_branch", ChatBranchIds(emptyMap(), emptyMap(), emptyMap()))
        override suspend fun selectVariant(target: ChatMessageTarget, variantId: String) = Unit
        override suspend fun deleteVariant(target: ChatMessageTarget, variantId: String) = ChatVariantDeletion(variantId, 1, null)
    }

    private inner class Generation : ChatGenerationOperations {
        override suspend fun submit(request: ChatGenerationRequest): TaskHandle {
            submitted += request
            return TaskHandle(taskId)
        }

        override fun observe(taskId: TaskId): Flow<ChatGenerationSnapshot> = stream

        override suspend fun cancel(taskId: TaskId) = RuntimeCancelResult.Requested(taskId)

        override suspend fun cancelVariant(taskId: TaskId, sessionId: String, variantId: String) = true
    }

    private companion object {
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
