package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentOptionsPayload
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatModelConfirmationPayload
import com.deepstudent.features.chat.api.ChatRunBudgetPayload
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission

object ChatGenerationTask {
    val KIND = TaskKind.parse("chat.conversation_turn")

    fun submission(request: ChatGenerationRequest): TaskSubmission {
        val session = request.sessionId
        val id = request.requestId
        val body = JsonValue.Object.Builder().put(
            "sessionId",
            session,
        ).put("requestId", id).put("fingerprint", fingerprint(request)).build()
        return TaskSubmission(KIND, body, dedupeKey = "$session:$id")
    }

    fun key(payload: JsonValue): String {
        val fields = payload as JsonValue.Object
        return "${JsonFields.string(fields, "sessionId")}:${JsonFields.string(fields, "requestId")}"
    }

    private fun fingerprint(request: ChatGenerationRequest): String = Digests.sha256HexUtf8(
        JsonValue.Object.Builder().putIfNotNull("revision", request.revision?.let(JsonValue::text))
            .put("intent", intent(request.intent)).put("models", JsonValue.array(request.models.map(::model)))
            .putIfNotNull("attachments", request.attachments?.let(ChatAttachmentOptionsPayload::encode)).build().canonical(),
    )

    private fun intent(value: ChatGenerationIntent): JsonValue.Object = JsonValue.Object.Builder().apply {
        when (value) {
            is ChatGenerationIntent.Send -> put("op", "send").put("content", value.content)
            is ChatGenerationIntent.Edit -> put("op", "edit").put("message", value.messageId).put("content", value.content)
            is ChatGenerationIntent.RetryMessage -> put("op", "retry").put("message", value.messageId)
            is ChatGenerationIntent.RetryVariants -> put("op", "variant").put("message", value.messageId).put("batch", value.batch)
        }
    }.build()

    private fun model(model: ChatGenerationModel): JsonValue.Object = JsonValue.Object.Builder()
        .put("model", model.modelId).put("profile", model.configId).put("route", model.route)
        .putIfNotNull("variant", model.retryVariantId?.let(JsonValue::text))
        .putIfNotNull("budget", model.budget?.let(ChatRunBudgetPayload::encode))
        .putIfNotNull("confirmation", model.confirmation?.let(ChatModelConfirmationPayload::encode)).build()
}
