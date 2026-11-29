package com.deepstudent.services.providers.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ProviderException
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMediaDecision
import com.deepstudent.services.providers.api.ProviderMediaKind
import com.deepstudent.services.providers.api.ProviderMediaMatrix
import com.deepstudent.services.providers.api.ProviderMediaPart
import com.deepstudent.services.providers.api.ProviderMediaUnsupportedCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderRole

/**
 * Protocol-native ordered media parts for user turns.
 *
 * Selection requires BOTH the resolved model capability flags
 * ([ModelCapabilities].images/audio) and the protocol's wire matrix; the MIME
 * type alone never decides. Frozen desktop contracts implemented:
 * - Responses (`providers/openai-responses.ts`): user images become
 *   `input_image` data URLs; documents become `input_file` with the provider
 *   `file_id` (upload owned elsewhere); `input_file` is only legal in user
 *   messages.
 * - Chat Completions (`providers/openai-chat.ts`): images become `image_url`
 *   data URLs; audio becomes `input_audio` for WAV/MP3 only.
 * - Anthropic (`providers/anthropic.ts`): images become `image` base64
 *   blocks; everything else is a fixed failure.
 * - Gemini (`adapters/gemini-openai-converter.ts`): images and audio become
 *   `inlineData` parts (audio is the explicit extension of the frozen
 *   converter shape); unsupported parts are counted/warned and never
 *   smuggled into text parts.
 *
 * Text stays protocol-native: Responses text parts use `input_text`; Gemini
 * user text parts carry only the `text` field. A turn without media returns
 * null so existing adapters keep their plain-string path.
 *
 * Each protocol delegates to its own [MediaWire] implementation, so a new
 * dialect is one object instead of another branch chain.
 */
internal object ProviderMediaPartEncoder {

    private val WIRES: Map<ProviderProtocol, MediaWire> = mapOf(
        ProviderProtocol.OPENAI_RESPONSES to ResponsesWire(),
        ProviderProtocol.OPENAI_CHAT_COMPLETIONS to ChatCompletionsWire(),
        ProviderProtocol.ANTHROPIC_MESSAGES to AnthropicWire(),
        ProviderProtocol.GOOGLE_GENERATE_CONTENT to GeminiWire(),
    )

    fun preparedContent(protocol: ProviderProtocol, message: ProviderMessage): JsonValue? {
        val media = message.nativeContent?.media ?: return null
        if (message.role != ProviderRole.USER) throw ProviderException(ProviderFailure(ProviderFailureCode.ATTACHMENT_UNSUPPORTED))
        return try {
            val parts = encodeUserContent(
                protocol,
                message.text,
                media.parts,
                media.capabilities,
                media.uploadedFileIds,
            ) as? JsonValue.Array
            if (media.uploadedDocuments.isEmpty()) parts else withUploadedFiles(protocol, message.text, parts, media.uploadedDocuments)
        } catch (_: ProviderMediaUnsupportedException) {
            throw ProviderException(ProviderFailure(ProviderFailureCode.ATTACHMENT_UNSUPPORTED))
        }
    }

    private fun withUploadedFiles(protocol: ProviderProtocol, text: String, parts: JsonValue.Array?, ids: List<String>): JsonValue.Array {
        if (protocol !=
            ProviderProtocol.OPENAI_RESPONSES
        ) {
            throw ProviderException(ProviderFailure(ProviderFailureCode.ATTACHMENT_UNSUPPORTED))
        }
        val prefix = parts?.values ?: listOfNotNull(text.takeIf(String::isNotEmpty)?.let { checkNotNull(WIRES[protocol]).textPart(it) })
        return JsonValue.array(prefix + ids.map { JsonValue.obj("type" to JsonValue.text("input_file"), "file_id" to JsonValue.text(it)) })
    }

    fun decisionFor(protocol: ProviderProtocol, part: ProviderMediaPart, capabilities: ModelCapabilities): ProviderMediaDecision =
        checkNotNull(WIRES[protocol]).decision(part, capabilities)

    /**
     * Encoded user-turn content: protocol-native text first, then ordered
     * media parts. Throws [ProviderMediaUnsupportedException] on the first
     * unsupported part (fixed failure, no silent drop). Returns null when the
     * turn has no media so callers keep the plain string path.
     */
    fun encodeUserContent(
        protocol: ProviderProtocol,
        text: String,
        parts: List<ProviderMediaPart>,
        capabilities: ModelCapabilities,
        uploadedFileIds: Map<String, String> = emptyMap(),
    ): JsonValue? {
        val wire = checkNotNull(WIRES[protocol])
        val encoded = parts.map { part ->
            when (val decision = wire.decision(part, capabilities)) {
                is ProviderMediaDecision.Supported -> wire.part(part, uploadedFileIds[part.durableId])

                is ProviderMediaDecision.Unsupported ->
                    throw ProviderMediaUnsupportedException(decision.code, decision.detail)
            }
        }
        if (encoded.isEmpty()) return null
        val items = mutableListOf<JsonValue>()
        if (text.isNotEmpty()) items += wire.textPart(text)
        items += encoded
        return JsonValue.array(items)
    }
}

/** One protocol's media wire rules; every dialect implements exactly these. */
private interface MediaWire {
    fun decision(part: ProviderMediaPart, capabilities: ModelCapabilities): ProviderMediaDecision

    fun part(part: ProviderMediaPart, uploadedFileId: String?): JsonValue

    fun textPart(text: String): JsonValue
}

/** Shared guards so each wire stays at a readable size. */
private fun capabilityFailure(capabilities: ModelCapabilities, kind: ProviderMediaKind): ProviderMediaDecision.Unsupported? = when (kind) {
    ProviderMediaKind.IMAGE ->
        if (capabilities.images) {
            null
        } else {
            ProviderMediaDecision.Unsupported(
                ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED,
                "model has no image capability",
            )
        }

    ProviderMediaKind.AUDIO ->
        if (capabilities.audio) {
            null
        } else {
            ProviderMediaDecision.Unsupported(
                ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED,
                "model has no audio capability",
            )
        }

    else -> null
}

private fun kindFailure(part: ProviderMediaPart, dialect: String): ProviderMediaDecision.Unsupported = ProviderMediaDecision.Unsupported(
    ProviderMediaUnsupportedCode.MEDIA_KIND_UNSUPPORTED,
    "$dialect ${part.kind.wireName}",
)

private fun formatFailure(dialect: String, media: String): ProviderMediaDecision.Unsupported =
    ProviderMediaDecision.Unsupported(ProviderMediaUnsupportedCode.MEDIA_FORMAT_UNSUPPORTED, "$dialect $media")

/** Frozen Responses matrix: user images plus uploaded documents, nothing else. */
private class ResponsesWire : MediaWire {
    override fun decision(part: ProviderMediaPart, capabilities: ModelCapabilities): ProviderMediaDecision = when (part.kind) {
        ProviderMediaKind.IMAGE -> decision(
            capabilities,
            part,
            ProviderMediaMatrix.RESPONSES_IMAGES,
            "responses",
        )

        ProviderMediaKind.DOCUMENT -> if (part.mediaType in ProviderMediaMatrix.RESPONSES_DOCUMENTS) {
            ProviderMediaDecision.Supported(part)
        } else {
            formatFailure("responses document media", part.mediaType)
        }

        else -> kindFailure(part, "responses")
    }

    override fun part(part: ProviderMediaPart, uploadedFileId: String?): JsonValue = when (part.kind) {
        ProviderMediaKind.IMAGE -> JsonValue.obj(
            "type" to JsonValue.text("input_image"),
            "image_url" to JsonValue.text("data:${part.mediaType};base64,${part.base64}"),
        )

        else -> {
            val fileId = uploadedFileId
                ?: throw ProviderMediaUnsupportedException(
                    ProviderMediaUnsupportedCode.PROTOCOL_MEDIA_UNSUPPORTED,
                    "responses document requires an uploaded file id",
                )
            JsonValue.obj("type" to JsonValue.text("input_file"), "file_id" to JsonValue.text(fileId))
        }
    }

    override fun textPart(text: String): JsonValue = JsonValue.obj(
        "type" to JsonValue.text("input_text"),
        "text" to JsonValue.text(text),
    )

    private fun decision(
        capabilities: ModelCapabilities,
        part: ProviderMediaPart,
        allowed: Set<String>,
        dialect: String,
    ): ProviderMediaDecision = capabilityFailure(capabilities, part.kind)
        ?: if (part.mediaType in allowed) ProviderMediaDecision.Supported(part) else formatFailure("$dialect image media", part.mediaType)
}

/** Frozen Chat Completions matrix: images plus input_audio (WAV/MP3 only). */
private class ChatCompletionsWire : MediaWire {
    override fun decision(part: ProviderMediaPart, capabilities: ModelCapabilities): ProviderMediaDecision = when (part.kind) {
        ProviderMediaKind.IMAGE -> imageDecision(capabilities, part)
        ProviderMediaKind.AUDIO -> audioDecision(capabilities, part)
        else -> kindFailure(part, "chat")
    }

    override fun part(part: ProviderMediaPart, uploadedFileId: String?): JsonValue = when (part.kind) {
        ProviderMediaKind.IMAGE -> JsonValue.obj(
            "type" to JsonValue.text("image_url"),
            "image_url" to JsonValue.obj("url" to JsonValue.text("data:${part.mediaType};base64,${part.base64}")),
        )

        else -> JsonValue.obj(
            "type" to JsonValue.text("input_audio"),
            "input_audio" to JsonValue.obj(
                "data" to JsonValue.text(part.base64),
                "format" to JsonValue.text(checkNotNull(ProviderMediaMatrix.chatAudioFormat(part.mediaType))),
            ),
        )
    }

    override fun textPart(text: String): JsonValue = JsonValue.obj(
        "type" to JsonValue.text("text"),
        "text" to JsonValue.text(text),
    )

    private fun imageDecision(capabilities: ModelCapabilities, part: ProviderMediaPart): ProviderMediaDecision =
        capabilityFailure(capabilities, part.kind)
            ?: if (part.mediaType in ProviderMediaMatrix.CHAT_IMAGES) {
                ProviderMediaDecision.Supported(part)
            } else {
                formatFailure("chat image media", part.mediaType)
            }

    private fun audioDecision(capabilities: ModelCapabilities, part: ProviderMediaPart): ProviderMediaDecision =
        capabilityFailure(capabilities, part.kind)
            ?: if (ProviderMediaMatrix.chatAudioFormat(part.mediaType) != null) {
                ProviderMediaDecision.Supported(part)
            } else {
                formatFailure("chat audio media", part.mediaType)
            }
}

/** Frozen Anthropic matrix: images only. */
private class AnthropicWire : MediaWire {
    override fun decision(part: ProviderMediaPart, capabilities: ModelCapabilities): ProviderMediaDecision = when (part.kind) {
        ProviderMediaKind.IMAGE -> capabilityFailure(capabilities, part.kind)
            ?: if (part.mediaType in ProviderMediaMatrix.ANTHROPIC_IMAGES) {
                ProviderMediaDecision.Supported(part)
            } else {
                formatFailure("anthropic image media", part.mediaType)
            }

        else -> kindFailure(part, "anthropic")
    }

    override fun part(part: ProviderMediaPart, uploadedFileId: String?): JsonValue = JsonValue.obj(
        "type" to JsonValue.text("image"),
        "source" to JsonValue.obj(
            "type" to JsonValue.text("base64"),
            "media_type" to JsonValue.text(part.mediaType),
            "data" to JsonValue.text(part.base64),
        ),
    )

    override fun textPart(text: String): JsonValue = JsonValue.obj(
        "type" to JsonValue.text("text"),
        "text" to JsonValue.text(text),
    )
}

/**
 * Frozen Gemini matrix via `inlineData`; audio is the explicit extension of
 * the same frozen converter part shape.
 */
private class GeminiWire : MediaWire {
    override fun decision(part: ProviderMediaPart, capabilities: ModelCapabilities): ProviderMediaDecision = when (part.kind) {
        ProviderMediaKind.IMAGE -> inlineDecision(capabilities, part, ProviderMediaMatrix.GEMINI_IMAGES)
        ProviderMediaKind.AUDIO -> inlineDecision(capabilities, part, ProviderMediaMatrix.GEMINI_AUDIO)
        else -> kindFailure(part, "gemini")
    }

    override fun part(part: ProviderMediaPart, uploadedFileId: String?): JsonValue = JsonValue.obj(
        "inlineData" to JsonValue.obj(
            "mimeType" to JsonValue.text(part.mediaType),
            "data" to JsonValue.text(part.base64),
        ),
    )

    /** Frozen Gemini user text parts carry only the `text` field. */
    override fun textPart(text: String): JsonValue = JsonValue.obj("text" to JsonValue.text(text))

    private fun inlineDecision(capabilities: ModelCapabilities, part: ProviderMediaPart, allowed: Set<String>): ProviderMediaDecision =
        capabilityFailure(capabilities, part.kind)
            ?: if (part.mediaType in allowed) {
                ProviderMediaDecision.Supported(part)
            } else {
                formatFailure("gemini ${part.kind.wireName} media", part.mediaType)
            }
}

/** Fixed failure carry-through; message keeps codes only, never bytes or names. */
class ProviderMediaUnsupportedException(val code: ProviderMediaUnsupportedCode, detail: String) : Exception("${code.wireName}: $detail")
