package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatGenerationPayloadTest {
    @Test fun onlyReferencesAndFingerprintsReachTheTaskLedger() {
        val model = ChatGenerationModel("model", "profile", JsonValue.parseObject("""{"headers":{"x-user-value":"private"}}"""))
        val request = ChatGenerationRequest("req-same", "sess_one", null, ChatGenerationIntent.Send("private body"), listOf(model))
        val submission = ChatGenerationTask.submission(request)
        assertEquals("chat.conversation_turn", submission.kind.value)
        assertEquals("sess_one:req-same", submission.dedupeKey)
        assertEquals(setOf("sessionId", "requestId", "fingerprint"), (submission.payload as JsonValue.Object).keys().toSet())
        assertEquals(submission, ChatGenerationTask.submission(request))
        val changed = ChatGenerationRequest("req-same", "sess_one", null, ChatGenerationIntent.Send("different"), listOf(model))
        assertEquals(submission.dedupeKey, ChatGenerationTask.submission(changed).dedupeKey)
        assertNotEquals(submission.payload, ChatGenerationTask.submission(changed).payload)
    }

    @Test fun retryOfABatchCannotContainDuplicateTargets() {
        val model = ChatGenerationModel("model", "profile", JsonValue.Object.EMPTY, retryVariantId = "var_one")
        assertThrows(IllegalArgumentException::class.java) {
            ChatGenerationRequest(
                "req",
                "sess_one",
                "0".repeat(64),
                ChatGenerationIntent.RetryVariants("msg_x", true),
                listOf(model, model),
            )
        }
    }
}
