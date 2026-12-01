package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.features.chat.api.TurnSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant

class ChatGenerationPlanTest {
    private val session = ChatSession("sess_test", "chat", "t", "t")
    private val first = ChatMessage("msg_first", session.id, "user", listOf("blk_first"), 1)
    private val answer = ChatMessage(
        "msg_answer",
        session.id,
        "assistant",
        listOf("blk_answer"),
        2,
        payload = MessagePayload(
            variants = JsonValue.parse(
                """[{"id":"var_ok","status":"success","modelId":"m","blockIds":["blk_answer"]},
            {"id":"var_cancel","status":"cancelled","modelId":"m","blockIds":[]}]""",
            ),
        ),
    )
    private val later = ChatMessage("msg_later", session.id, "user", emptyList(), 3)
    private val source = ChatGenerationSource(
        ChatContextHistory(
            TurnSnapshot.freeze(
                ChatConversation(
                    session,
                    listOf(first, answer, later),
                    listOf(ChatBlock("blk_first", first.id, "content", "success", 0, BlockDetails(content = "first"))),
                ),
            ),
            null,
        ),
        "0".repeat(64),
    )
    private val task = TaskId.parse("task_s315_plan")

    @Test fun wholeRetryFreezesPrefixAndKeepsAssistantId() {
        val plan = plan(ChatGenerationIntent.RetryMessage(answer.id))
        assertEquals(first.id, plan.user.id)
        assertEquals("first", plan.prompt)
        assertEquals(answer.id, plan.assistantId)
        assertEquals(listOf(answer.id, later.id), plan.removedIds)
        assertEquals(listOf(first.id), plan.history?.turn?.conversation?.messages?.map { it.id })
        assertFalse(plan.variantResponse)
    }

    @Test fun variantRetryDoesNotRemoveTailOrChangeStableVariantId() {
        val plan = plan(ChatGenerationIntent.RetryVariants(answer.id), "var_cancel")
        assertEquals("var_cancel", plan.slots.single().id)
        assertEquals(emptyList<String>(), plan.removedIds)
        assertEquals(listOf(first.id, answer.id, later.id), plan.history?.turn?.conversation?.messages?.map { it.id })
        assertThrows(DstuException::class.java) { plan(ChatGenerationIntent.RetryVariants(answer.id), "var_ok") }
        assertEquals("var_ok", plan(ChatGenerationIntent.RetryVariants(answer.id, true), "var_ok").slots.single().id)
    }

    @Test fun parallelSendAllocatesDeterministicDistinctSlots() {
        val request = ChatGenerationRequest("x", session.id, null, ChatGenerationIntent.Send("new"), listOf(model(), model()))
        val a = ChatGenerationPlanner.plan(source, request, task, 1, Instant.EPOCH)
        val b = ChatGenerationPlanner.plan(source, request, task, 1, Instant.EPOCH)
        assertEquals(a.slots.map { it.id }, b.slots.map { it.id })
        assertNotEquals(a.slots.first().id, a.slots.last().id)
        assertEquals(2, a.slots.size)
    }

    private fun plan(intent: ChatGenerationIntent, variant: String? = null): ChatGenerationPlan = ChatGenerationPlanner.plan(
        source,
        ChatGenerationRequest("x", session.id, source.revision, intent, listOf(model(variant))),
        task,
        1,
        Instant.EPOCH,
    )

    private fun model(variant: String? = null) = ChatGenerationModel("m", "cfg", JsonValue.Object.EMPTY, retryVariantId = variant)
}
