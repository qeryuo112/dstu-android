package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.BlockStorage
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MessagePayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatHistoryRewindTest {
    private val session = ChatSession("sess_a", "chat", "t", "t")
    private val user = ChatMessage(
        "msg_u",
        session.id,
        "user",
        listOf("blk_u"),
        1,
        payload = MessagePayload(
            metadata = JsonValue.parse("""{"canonicalContent":[{"kind":"text","text":"old"}],"unknown":5}"""),
            attachments = JsonValue.parse("""[{"id":"att_foo"}]"""),
        ),
    )
    private val assistant = ChatMessage("msg_a", session.id, "assistant", emptyList(), 1)
    private val tail = ChatMessage("msg_tail", session.id, "user", emptyList(), 2)
    private val block = ChatBlock(
        "blk_u",
        user.id,
        "content",
        "success",
        0,
        BlockDetails(content = "old"),
        storage = BlockStorage(llmContent = "stale request"),
    )
    private val history = ChatConversation(session, listOf(user, assistant, tail), listOf(block))

    @Test fun editKeepsUserIdentityAndAttachmentsButClearsOldReplay() {
        val plan = ChatHistoryRewind.edit(history, user.id, "new text")
        assertEquals(listOf(assistant.id, tail.id), plan.removedMessageIds)
        assertEquals(user.id, plan.user.id)
        assertEquals(user.payload.attachments, plan.user.payload.attachments)
        assertEquals(JsonValue.parse("""{"unknown":5}"""), plan.user.payload.metadata)
        assertEquals(block.id, plan.editedBlock!!.id)
        assertEquals("new text", plan.editedBlock!!.details.content)
        assertNull(plan.editedBlock!!.storage.llmContent)
    }

    @Test fun retryReusesAssistantIdentityAndNearestPrecedingUserWithoutReinsertingIt() {
        val plan = ChatHistoryRewind.retry(history, assistant.id)
        assertEquals(listOf(assistant.id, tail.id), plan.removedMessageIds)
        assertEquals(assistant.id, plan.reusedAssistantId)
        assertEquals(user, plan.user)
        assertEquals("old", plan.prompt)
        assertNull(plan.editedBlock)
    }

    @Test fun invalidTargetOrBlankEditCannotProduceARewind() {
        assertThrows(DstuException::class.java) { ChatHistoryRewind.edit(history, user.id, "　 ") }
        assertThrows(DstuException::class.java) { ChatHistoryRewind.edit(history, assistant.id, "text") }
        assertThrows(DstuException::class.java) { ChatHistoryRewind.retry(history, "msg_missing") }
        assertThrows(DstuException::class.java) { ChatHistoryRewind.retry(history.copy(messages = listOf(assistant)), assistant.id) }
    }
}
