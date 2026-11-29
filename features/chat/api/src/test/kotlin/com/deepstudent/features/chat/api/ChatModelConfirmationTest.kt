package com.deepstudent.features.chat.api

import com.deepstudent.core.common.json.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatModelConfirmationTest {
    @Test fun confirmationRoundTripsButNeverAppliesToADifferentTarget() {
        val confirmation = ChatModelConfirmation("https://model.example.test/v1", "unknown", 32_768, images = true, inputLimit = 20_000)
        val serialized = ChatModelConfirmationPayload.encode(confirmation).literal()
        assertEquals(confirmation, ChatModelConfirmationPayload.decode(JsonValue.parseObject(serialized)))
        assertTrue(confirmation.appliesTo(confirmation.endpoint, confirmation.model))
        assertFalse(confirmation.appliesTo("https://another.example.test/v1", confirmation.model))
        assertFalse(confirmation.appliesTo(confirmation.endpoint, "different-model"))
        assertFalse(confirmation.appliesTo(confirmation.endpoint, confirmation.model, ChatAttachmentOptions(emptyList(), false, false)))
        assertTrue(confirmation.appliesTo(confirmation.endpoint, confirmation.model, ChatAttachmentOptions(emptyList(), true, false)))
        assertFalse(confirmation.toString().contains("model.example.test"))
    }

    @Test fun confirmationCanNotSetAnInputLimitAboveItsWindow() {
        assertThrows(IllegalArgumentException::class.java) {
            ChatModelConfirmation("https://model.example.test/v1", "unknown", 8_192, inputLimit = 8_193)
        }
    }
}
