package com.deepstudent.features.chat.api

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue

/** User confirmation belongs to exactly one endpoint/model draft. It is not inferred from an endpoint name. */
data class ChatModelConfirmation(
    val endpoint: String,
    val model: String,
    val window: Int,
    val images: Boolean = false,
    val audio: Boolean = false,
    val inputLimit: Int? = null,
) {
    init {
        require(endpoint.isNotBlank() && endpoint.length <= 2048 && model.isNotBlank() && model.length <= 512) {
            "invalid chat model target"
        }
        require(window in 8_192..2_000_000 && (inputLimit == null || inputLimit in 1..window)) { "invalid chat model budget" }
    }

    fun appliesTo(endpoint: String, model: String?, attachments: ChatAttachmentOptions? = null): Boolean =
        this.endpoint == endpoint && this.model == model && attachments.matchesMedia()

    private fun ChatAttachmentOptions?.matchesMedia(): Boolean =
        this == null || (images == this@ChatModelConfirmation.images && audio == this@ChatModelConfirmation.audio)

    override fun toString(): String = "ChatModelConfirmation(redacted)"
}

object ChatModelConfirmationPayload {
    fun encode(value: ChatModelConfirmation): JsonValue.Object = JsonValue.Object.Builder().apply {
        put("endpoint", value.endpoint)
        put("model", value.model)
        put("window", value.window)
        put("images", value.images)
        put("audio", value.audio)
        value.inputLimit?.let { put("inputLimit", it) }
    }.build()

    fun decode(value: JsonValue.Object): ChatModelConfirmation = ChatModelConfirmation(
        JsonFields.string(value, "endpoint"),
        JsonFields.string(value, "model"),
        JsonFields.integer(value, "window").checkedInt(),
        JsonFields.boolean(value, "images"),
        JsonFields.boolean(value, "audio"),
        JsonFields.optionalInteger(value, "inputLimit")?.checkedInt(),
    )

    private fun Long.checkedInt(): Int {
        require(this in 0L..Int.MAX_VALUE.toLong()) { "invalid chat model budget" }
        return toInt()
    }
}
