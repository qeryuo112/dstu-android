package com.deepstudent.features.chat.api

import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import java.util.Collections

/** References only: drafts never own file bytes or provider credentials. */
data class DraftAttachmentReference(
    val resourceId: ResourceId,
    val attachmentId: String,
    val sha256: String,
    val name: String = attachmentId,
) {
    init {
        require(ID.matches(attachmentId) && HASH.matches(sha256) && name.isNotBlank() && name.length <= 512) {
            "invalid draft attachment reference"
        }
    }

    override fun toString(): String = "DraftAttachmentReference(redacted)"

    private companion object {
        val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val HASH = Regex("[a-f0-9]{64}")
    }
}

class ChatAttachmentOptions(
    references: List<DraftAttachmentReference>,
    val images: Boolean,
    val audio: Boolean,
    val filesEnabled: Boolean = false,
) {
    val references: List<DraftAttachmentReference> = Collections.unmodifiableList(ArrayList(references))

    init {
        require(
            references.size <= MAX_COUNT && references.map {
                it.attachmentId
            }.distinct().size == references.size,
        ) { "invalid attachment count" }
    }

    override fun toString(): String = "ChatAttachmentOptions(count=${references.size})"

    companion object {
        const val MAX_COUNT = 20
    }
}

object ChatAttachmentOptionsPayload {
    fun encode(value: ChatAttachmentOptions): JsonValue.Object = JsonValue.Object.Builder()
        .put("images", value.images).put("audio", value.audio).put("deepseek.chat.files", value.filesEnabled)
        .put("items", JsonValue.array(value.references.map(::encodeReference))).build()

    fun decode(value: JsonValue.Object): ChatAttachmentOptions {
        val items = (value["items"] as? JsonValue.Array)?.values ?: JsonFields.fieldError("items", "must be an array")
        require(items.size <= ChatAttachmentOptions.MAX_COUNT) { "invalid attachment count" }
        val upload = value["deepseek.chat.files"]?.let { JsonFields.boolean(value, "deepseek.chat.files") } ?: false
        return ChatAttachmentOptions(
            items.map(::decodeReference),
            JsonFields.boolean(value, "images"),
            JsonFields.boolean(value, "audio"),
            upload,
        )
    }

    private fun encodeReference(value: DraftAttachmentReference) = JsonValue.Object.Builder()
        .put("resourceId", value.resourceId.value).put("attachmentId", value.attachmentId)
        .put("sha256", value.sha256).put("name", value.name).build()

    private fun decodeReference(value: JsonValue): DraftAttachmentReference {
        val row = value as? JsonValue.Object ?: JsonFields.fieldError("item", "must be an object")
        return DraftAttachmentReference(
            ResourceId.parse(JsonFields.string(row, "resourceId")),
            JsonFields.string(row, "attachmentId"),
            JsonFields.string(row, "sha256"),
            JsonFields.string(row, "name"),
        )
    }
}

data class ChatDraft(
    val endpoint: String = "",
    val prompt: String = "",
    val model: String = "",
    val attachments: List<DraftAttachmentReference> = emptyList(),
    val images: Boolean = false,
    val audio: Boolean = false,
    val confirmation: ChatModelConfirmation? = null,
) {
    fun currentConfirmation(): ChatModelConfirmation? = confirmation?.takeIf {
        it.appliesTo(endpoint, model.trim()) && it.images == images && it.audio == audio
    }

    override fun toString(): String = "ChatDraft(attachments=${attachments.size})"
}

interface ChatPanelDrafts {
    suspend fun load(): ChatDraft
    suspend fun save(draft: ChatDraft)
    suspend fun submit(draft: ChatDraft): com.deepstudent.core.common.id.TaskId
}
