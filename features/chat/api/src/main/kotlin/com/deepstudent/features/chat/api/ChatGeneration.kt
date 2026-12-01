package com.deepstudent.features.chat.api

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.runtime.api.RuntimeCancelResult
import com.deepstudent.services.runtime.api.TaskHandle
import kotlinx.coroutines.flow.Flow
import java.util.Collections

sealed interface ChatGenerationIntent {
    class Send(val content: String) : ChatGenerationIntent {
        override fun toString() = "Send(redacted)"
    }

    class Edit(val messageId: String, val content: String) : ChatGenerationIntent {
        override fun toString() = "Edit(redacted)"
    }

    data class RetryMessage(val messageId: String) : ChatGenerationIntent
    data class RetryVariants(val messageId: String, val batch: Boolean = false) : ChatGenerationIntent
}

class ChatGenerationModel(
    val modelId: String,
    val configId: String,
    val route: JsonValue.Object,
    val budget: ChatRunBudget? = null,
    val confirmation: ChatModelConfirmation? = null,
    val retryVariantId: String? = null,
) {
    init {
        require(modelId.isNotBlank() && modelId.length <= 512 && configId.isNotBlank() && configId.length <= 128)
        require(retryVariantId != "")
    }

    override fun toString(): String = "ChatGenerationModel(redacted)"
}

class ChatGenerationRequest(
    val requestId: String,
    val sessionId: String,
    val revision: String?,
    val intent: ChatGenerationIntent,
    models: List<ChatGenerationModel>,
    val attachments: ChatAttachmentOptions? = null,
) {
    val models: List<ChatGenerationModel> = Collections.unmodifiableList(ArrayList(models))

    init {
        require(requestId.matches(ID) && sessionId.matches(SESSION)) { "invalid chat generation identity" }
        require(revision == null || revision.matches(REVISION)) { "invalid chat history revision" }
        require(intent is ChatGenerationIntent.Send || revision != null) { "chat mutation requires a history revision" }
        require(models.size in 1..10) { "invalid chat variant count" }
        val retryIds = models.mapNotNull(ChatGenerationModel::retryVariantId)
        require((intent is ChatGenerationIntent.RetryVariants) == retryIds.isNotEmpty()) { "invalid retry targets" }
        require(retryIds.isEmpty() || (retryIds.size == models.size && retryIds.distinct().size == retryIds.size)) {
            "duplicate retry target"
        }
        require(intent !is ChatGenerationIntent.RetryVariants || intent.batch || models.size == 1) { "single retry requires one variant" }
        require(intent is ChatGenerationIntent.Send || intent is ChatGenerationIntent.Edit || attachments == null) {
            "retry uses stored attachments"
        }
    }

    override fun toString(): String = "ChatGenerationRequest(redacted)"

    private companion object {
        val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val SESSION = Regex("(?:sess_|agent_|subagent_)[A-Za-z0-9_-]{1,120}")
        val REVISION = Regex("[0-9a-f]{64}")
    }
}

interface ChatGenerationOperations {
    suspend fun submit(request: ChatGenerationRequest): TaskHandle
    fun observe(taskId: TaskId): Flow<ChatGenerationSnapshot>
    suspend fun cancel(taskId: TaskId): RuntimeCancelResult
    suspend fun cancelVariant(taskId: TaskId, sessionId: String, variantId: String): Boolean
}
