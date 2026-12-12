package com.deepstudent.features.chat.ui

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.api.ChatRunBudget

/** Thinking follows the registered provider parameters; the UI never invents a transport field. */
enum class ChatThinkingMode(val label: String) {
    DEFAULT("默认"),
    ENABLED("开启"),
    DISABLED("关闭"),
}

data class ChatVendorDraft(
    val providerType: String = "custom",
    val protocol: String = "openai_chat_completions",
    val authMode: String = "none",
    val credentialReference: String = "",
    val baseUrl: String = "",
)

data class ChatProfileDraft(
    val configId: String = "",
    val model: String = "",
    val window: String = "",
    val images: Boolean = false,
    val audio: Boolean = false,
    val tools: Boolean = true,
    val thinking: ChatThinkingMode = ChatThinkingMode.DEFAULT,
)

/** One explicit provider/profile pair; no credential bytes and no guessed authentication. */
data class ChatModelTarget(val vendor: ChatVendorDraft, val profile: ChatProfileDraft)

object ChatModelRoutes {
    const val VENDOR_ID = "chat-vendor"

    fun route(target: ChatModelTarget): JsonValue.Object {
        val vendor = target.vendor
        val profile = target.profile
        val credential = vendor.credentialReference.trim().takeIf { vendor.authMode != "none" && it.isNotEmpty() }
        return JsonValue.obj(
            "vendor" to JsonValue.obj(
                "id" to JsonValue.text(VENDOR_ID),
                "providerType" to JsonValue.text(vendor.providerType.trim()),
                "name" to JsonValue.text("chat"),
                "baseUrl" to JsonValue.text(vendor.baseUrl.trim()),
                "authMode" to JsonValue.text(vendor.authMode.trim()),
                "protocol" to JsonValue.text(vendor.protocol.trim()),
                "headers" to JsonValue.Object.EMPTY,
            ).let { if (credential == null) it else it.withField("credentialKey", JsonValue.text(credential)) },
            "profile" to JsonValue.obj(
                "id" to JsonValue.text(profile.configId.trim()),
                "vendorId" to JsonValue.text(VENDOR_ID),
                "model" to JsonValue.text(profile.model.trim()),
                "label" to JsonValue.text(profile.model.trim()),
                "adapter" to JsonValue.text("general"),
                "protocol" to JsonValue.text(vendor.protocol.trim()),
                "parameters" to JsonValue.obj(
                    "maxOutputTokens" to JsonValue.integer(512),
                    "temperature" to JsonValue.integer(0),
                    "extraBody" to JsonValue.Object.EMPTY,
                ),
                "reasoning" to reasoning(profile.thinking),
                "enabled" to JsonValue.bool(true),
                "status" to JsonValue.text("active"),
                "isBuiltin" to JsonValue.bool(false),
                "capabilities" to JsonValue.obj(
                    "text" to JsonValue.bool(true),
                    "streaming" to JsonValue.bool(true),
                    "tools" to JsonValue.bool(profile.tools),
                    "images" to JsonValue.bool(profile.images),
                    "audio" to JsonValue.bool(profile.audio),
                    "video" to JsonValue.bool(false),
                ),
                "features" to JsonValue.obj(
                    "reasoning" to JsonValue.bool(profile.thinking == ChatThinkingMode.ENABLED),
                    "embeddings" to JsonValue.bool(false),
                    "imageGeneration" to JsonValue.bool(false),
                    "reranking" to JsonValue.bool(false),
                    "favorite" to JsonValue.bool(false),
                ),
            ),
        )
    }

    fun confirmation(target: ChatModelTarget): ChatModelConfirmation? {
        val profile = target.profile
        val window = profile.window.toIntOrNull() ?: return null
        return runCatching {
            ChatModelConfirmation(target.vendor.baseUrl.trim(), profile.model.trim(), window, profile.images, profile.audio)
        }.getOrNull()
    }

    fun generationModel(target: ChatModelTarget, sessionId: String, retryVariantId: String? = null): ChatGenerationModel? {
        val profile = target.profile
        if (profile.model.isBlank() || profile.configId.isBlank() || target.vendor.baseUrl.isBlank()) return null
        val confirmation = confirmation(target) ?: return null
        return runCatching {
            ChatGenerationModel(
                profile.model.trim(),
                profile.configId.trim(),
                route(target),
                budget = ChatRunBudget(budgetRoot(sessionId)),
                confirmation = confirmation,
                retryVariantId = retryVariantId,
            )
        }.getOrNull()
    }

    /** One local task-tree root per session; the frozen round store requires an explicit budget. */
    private fun budgetRoot(sessionId: String): String = "$sessionId.budget"

    private fun reasoning(mode: ChatThinkingMode): JsonValue.Object = when (mode) {
        ChatThinkingMode.DEFAULT -> JsonValue.Object.EMPTY
        ChatThinkingMode.ENABLED -> JsonValue.obj("thinkingEnabled" to JsonValue.bool(true), "includeThoughts" to JsonValue.bool(true))
        ChatThinkingMode.DISABLED -> JsonValue.obj("thinkingEnabled" to JsonValue.bool(false))
    }

    private fun JsonValue.Object.withField(key: String, value: JsonValue): JsonValue.Object =
        JsonValue.Object.Builder().putAll(this).put(key, value).build()
}
