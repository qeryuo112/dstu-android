package com.deepstudent.app.runtime.automation

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatModelConfirmation

/** Provider, protocol and the opaque credential reference that belong to one confirmed profile. */
internal data class AutomationModelAuth(
    val providerType: String,
    val protocol: String,
    val authMode: String,
    val credentialReference: String? = null,
) {
    override fun toString(): String = "AutomationModelAuth(providerType=$providerType, protocol=$protocol, authMode=$authMode)"
}

/** A locally confirmed provider profile. Only export-safe fields; no token, header or body. */
internal data class AutomationModelDraft(
    val profileId: String,
    val endpoint: String,
    val modelId: String,
    val window: Int,
    val auth: AutomationModelAuth,
    val inputLimit: Int? = null,
) {
    val providerType: String get() = auth.providerType
    val protocol: String get() = auth.protocol
    val authMode: String get() = auth.authMode
    val credentialReference: String? get() = auth.credentialReference

    override fun toString(): String =
        "AutomationModelDraft(profileId=$profileId, providerType=$providerType, modelId=$modelId, protocol=$protocol)"
}

/** Route building shared by graph and definition callers; never performs a network call. */
internal object AutomationModelRoute {

    fun route(draft: AutomationModelDraft): JsonValue.Object = JsonValue.Object.Builder()
        .put("vendor", vendor(draft))
        .put("profile", profile(draft))
        .build()

    private fun vendor(draft: AutomationModelDraft): JsonValue.Object = JsonValue.Object.Builder()
        .put("id", draft.providerType)
        .put("providerType", draft.providerType)
        .put("name", draft.providerType)
        .put("baseUrl", draft.endpoint)
        .put("authMode", draft.authMode)
        .put("protocol", draft.protocol)
        .put("headers", JsonValue.Object.EMPTY)
        .apply { draft.credentialReference?.let { put("credentialKey", it) } }
        .build()

    private fun profile(draft: AutomationModelDraft): JsonValue.Object = JsonValue.Object.Builder()
        .put("id", draft.profileId)
        .put("vendorId", draft.providerType)
        .put("model", draft.modelId)
        .put("label", draft.modelId)
        .put("protocol", draft.protocol)
        .put("adapter", "general")
        .put(
            "parameters",
            JsonValue.obj(
                "maxOutputTokens" to JsonValue.integer(512),
                "temperature" to JsonValue.Number.raw("0"),
                "extraBody" to JsonValue.Object.EMPTY,
            ),
        )
        .put("reasoning", JsonValue.Object.EMPTY)
        .put("enabled", true)
        .put("status", "active")
        .put("isBuiltin", false)
        .put("capabilities", capabilities(tools = true))
        .put("features", features())
        .apply { draft.inputLimit?.let { put("inputLimit", it) } }
        .build()

    private fun capabilities(tools: Boolean) = JsonValue.obj(
        "text" to JsonValue.bool(true),
        "streaming" to JsonValue.bool(true),
        "tools" to JsonValue.bool(tools),
        "images" to JsonValue.bool(false),
        "audio" to JsonValue.bool(false),
        "video" to JsonValue.bool(false),
    )

    private fun features() = JsonValue.obj(
        "reasoning" to JsonValue.bool(false),
        "embeddings" to JsonValue.bool(false),
        "imageGeneration" to JsonValue.bool(false),
        "reranking" to JsonValue.bool(false),
        "favorite" to JsonValue.bool(false),
    )

    fun confirmation(draft: AutomationModelDraft): ChatModelConfirmation = ChatModelConfirmation(
        endpoint = draft.endpoint,
        model = draft.modelId,
        window = draft.window,
        inputLimit = draft.inputLimit,
    )

    fun model(draft: AutomationModelDraft): ChatGenerationModel = ChatGenerationModel(
        modelId = draft.modelId,
        configId = draft.profileId,
        route = route(draft),
        confirmation = confirmation(draft),
    )
}
