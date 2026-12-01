package com.deepstudent.app.runtime

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderNativeHistory
import com.deepstudent.services.providers.api.ProviderNativeMessage
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderResponsesHistory
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ResponsesMetadataKind

/** Responses items use the existing desktop message metadata, never a new database column. */
internal class MainProviderReplyHistory {
    private var reasoning: JsonValue.Object? = null
    private var scope: String? = null
    private val search = LinkedHashSet<JsonValue.Object>()

    suspend fun consume(event: ProviderStreamEvent, visible: ProviderEventSink) {
        when (event) {
            is ProviderStreamEvent.ResponsesMetadata -> collect(event)
            is ProviderStreamEvent.Completed -> Unit
            else -> visible.emit(event)
        }
    }

    fun metadata(native: ProviderNativeHistory?): JsonValue.Object? {
        val builder = JsonValue.Object.Builder()
        scope?.let { builder.put("stateScope", it) }
        reasoning?.let { builder.put(RESPONSE_ITEMS, JsonValue.obj(FINAL_ITEM to it)) }
        if (search.isNotEmpty()) builder.put(SEARCH_ITEMS, JsonValue.array(search.toList()))
        native?.let { nativeMetadata(it)?.let { state -> builder.put("providerState", state) } }
        return builder.build().takeUnless(JsonValue.Object::isEmpty)
    }

    private fun collect(event: ProviderStreamEvent.ResponsesMetadata) {
        val target = event.stateScope ?: return
        if (scope != null && scope != target) return
        val item = runCatching { JsonValue.parseObject(event.rawJson) }.getOrNull() ?: return
        when (event.kind) {
            ResponsesMetadataKind.REASONING_ITEM -> reasoning = item
            ResponsesMetadataKind.WEB_SEARCH -> search += item
            ResponsesMetadataKind.ANNOTATIONS -> return
        }
        scope = target
    }
}

internal fun storedAssistantReplay(message: ChatMessage, text: String, thinking: String? = null): ProviderMessage {
    val meta = message.replayMetadata()
    val responses = readResponses(meta)
    val native = readNative(meta)?.let { ProviderNativeMessage(state = it) }
    return ProviderMessage(ProviderRole.ASSISTANT, text, reasoningContent = thinking, responses = responses, nativeContent = native)
}

internal fun ChatMessage.replayMetadata(): JsonValue.Object? {
    val variants = variantItems().orEmpty()
    if (variants.isEmpty()) return payload.metadata as? JsonValue.Object
    return variants.firstOrNull { it.id == links.activeVariantId }?.metadata as? JsonValue.Object
}

private fun nativeMetadata(native: ProviderNativeHistory): JsonValue.Object? {
    val items = runCatching { JsonValue.parse(native.payloadJson) }.getOrNull() ?: return null
    return JsonValue.obj("stateScope" to JsonValue.text(native.stateScope), "items" to items)
}

private fun readNative(meta: JsonValue.Object?): ProviderNativeHistory? {
    val native = meta?.get("providerState") as? JsonValue.Object ?: return null
    val scope = (native["stateScope"] as? JsonValue.Text)?.value ?: return null
    val items = native["items"] ?: return null
    val tuple = runCatching { JsonValue.parse(scope) as? JsonValue.Array }.getOrNull()
    val protocol = (tuple?.values?.getOrNull(3) as? JsonValue.Text)?.value
    val dialect = ProviderProtocol.entries.firstOrNull { it.wireName == protocol } ?: return null
    return runCatching { ProviderNativeHistory(dialect, scope, items.literal()) }.getOrNull()
}

private fun readResponses(meta: JsonValue.Object?): ProviderResponsesHistory? {
    val scope = (meta?.get("stateScope") as? JsonValue.Text)?.value ?: return null
    val reasoning = (meta[RESPONSE_ITEMS] as? JsonValue.Object)?.get(FINAL_ITEM) as? JsonValue.Object
    val search = meta[SEARCH_ITEMS] as? JsonValue.Array
    if (reasoning == null && search == null) return null
    return ProviderResponsesHistory(reasoningItemJson = reasoning?.literal(), webSearchItemsJson = search?.literal(), stateScope = scope)
}

private const val RESPONSE_ITEMS = "responseReasoningItems"
private const val SEARCH_ITEMS = "openai_responses_web_search_items"
private const val FINAL_ITEM = "__final_assistant__"
