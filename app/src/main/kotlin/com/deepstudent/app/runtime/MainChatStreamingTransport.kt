package com.deepstudent.app.runtime

import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.chat.api.ChatStreamTransport
import com.deepstudent.features.chat.api.ChatTurnEvent
import com.deepstudent.features.chat.api.ChatTurnEventSink
import com.deepstudent.features.chat.api.ChatTurnIds
import com.deepstudent.features.chat.api.ChatTurnRequest
import com.deepstudent.features.chat.api.ChatTurnTransport
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.backend.context.ContextTurn
import com.deepstudent.platform.security.CredentialKey
import com.deepstudent.platform.security.CredentialStore
import com.deepstudent.platform.security.CredentialStoreException
import com.deepstudent.services.providers.api.AuthMode
import com.deepstudent.services.providers.api.CredentialReference
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ModelRuntime
import com.deepstudent.services.providers.api.ProviderAdapterLocator
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderCredential
import com.deepstudent.services.providers.api.ProviderCredentialStore
import com.deepstudent.services.providers.api.ProviderEventSink
import com.deepstudent.services.providers.api.ProviderException
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderNativeMessage
import com.deepstudent.services.providers.api.ProviderProtocol
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ProviderStreamEvent
import com.deepstudent.services.providers.api.ProviderUsage
import com.deepstudent.services.providers.api.VendorConfig
import com.deepstudent.services.providers.api.VendorConnection
import com.deepstudent.services.providers.api.VendorIdentity
import com.deepstudent.services.providers.api.VendorProtocolDefaults
import com.deepstudent.services.runtime.api.RuntimeTaskInterruptedException
import kotlinx.coroutines.CancellationException

internal class MainChatStreamingTransport(
    private val legacy: ChatStreamTransport,
    private val providers: ProviderConfigService,
    private val credentials: ProviderCredentialStore,
    private val adapters: ProviderAdapterLocator,
    private val context: MainCompiledChatContext,
    private val attachments: MainChatAttachments? = null,
    private val modelPolicy: MainChatModelPolicy? = null,
) : ChatTurnTransport {
    override suspend fun collect(request: ChatTurnRequest, sink: ChatTurnEventSink) {
        val model = request.model
        if (model == null) {
            collectLegacy(request, sink)
            return
        }
        val selected = select(request, model)
        val confirmed = modelPolicy?.requireModel(selected, request.options.confirmation, request.attachments)
        val selection = confirmed?.selection ?: selected
        val prepared = prepareAttachments(request, selection)
        val ids = ChatTurnIds.of(request.taskId, request.generation)
        val turn = MainProviderTurn(
            selection,
            request.sessionId,
            ProviderMessage(ProviderRole.USER, request.prompt),
            context = MainTurnContext(references = prepared?.text.orEmpty()),
        )
        val compiled = context.compile(
            turn,
            request.taskId.value,
            ContextTurn(request.sessionId, request.prompt, ids.userId, ids.assistantId),
            confirmed,
            prepared?.media,
        )
        if (!compiled.fits) throw ProviderException(ProviderFailure(ProviderFailureCode.CONTEXT_WINDOW_EXCEEDED))
        prepared?.let { sink.emit(ChatTurnEvent.PreparedAttachments(it.records)) }
        sink.emit(ChatTurnEvent.CompiledInputEstimate(compiled.estimatedInputTokens))
        val result = providers.call(
            selection = selection,
            messages = compiled.messages(prepared?.media),
            sessionId = request.sessionId,
            access = ProviderCallAccess(credentials, adapters),
            events = directTurnEvents(model, sink),
        )
        finishDirectTurn(result, model, sink)
    }

    private suspend fun finishDirectTurn(
        result: ProviderResult<com.deepstudent.services.providers.api.ProviderStreamResult>,
        model: String,
        sink: ChatTurnEventSink,
    ) {
        when (result) {
            is ProviderResult.Success -> {
                result.value.usage?.let { sink.emit(ChatTurnEvent.Usage(it.forModel(model))) }
                sink.emit(ChatTurnEvent.Completed)
            }

            is ProviderResult.Failure -> {
                if (result.failure.code == ProviderFailureCode.STREAM_TRUNCATED) throw RuntimeTaskInterruptedException()
                throw ProviderException(result.failure)
            }

            ProviderResult.Cancelled -> throw CancellationException("provider call cancelled")
        }
    }

    private suspend fun collectLegacy(request: ChatTurnRequest, sink: ChatTurnEventSink) {
        if (!request.attachments?.references.isNullOrEmpty()) {
            throw ProviderException(ProviderFailure(ProviderFailureCode.ATTACHMENT_UNSUPPORTED))
        }
        legacy.collect(ChatStreamRequest(request.endpoint, request.prompt)) { sink.emit(ChatTurnEvent.Text(it)) }
        sink.emit(ChatTurnEvent.Completed)
    }

    private suspend fun prepareAttachments(request: ChatTurnRequest, selection: ProviderSelection): PreparedChatAttachments? {
        val options = request.attachments?.takeIf { it.references.isNotEmpty() } ?: return null
        val target = when (val resolved = providers.resolve(selection)) {
            is ProviderResult.Success -> resolved.value
            is ProviderResult.Failure -> throw ProviderException(resolved.failure)
            ProviderResult.Cancelled -> throw CancellationException("provider route selection cancelled")
        }
        val preparation = checkNotNull(attachments) { "chat attachment preparation unavailable" }
        return preparation.prepare(options, target, request.taskId)
    }

    private fun directTurnEvents(model: String, sink: ChatTurnEventSink) = ProviderEventSink { event ->
        when (event) {
            is ProviderStreamEvent.UsageReported -> sink.emit(ChatTurnEvent.Usage(event.usage.forModel(model)))

            // Only normalized text, thinking and tool frames reach the turn sink; private metadata
            // and the provider's own completion are not turn events.
            else -> event.toChatBlockEvent()?.let { sink.emit(it) }
        }
    }

    private fun select(request: ChatTurnRequest, model: String): ProviderSelection {
        val reference = request.credentialReference?.let(::CredentialReference)
        val vendor = VendorConfig(
            identity = VendorIdentity(DIRECT_CHAT_VENDOR, PROVIDER_ID),
            connection = VendorConnection(request.endpoint, if (reference == null) AuthMode.NONE else AuthMode.BEARER_API_KEY, reference),
            protocolDefaults = VendorProtocolDefaults(ProviderProtocol.OPENAI_CHAT_COMPLETIONS),
        )
        val media = request.attachments
        val runtime = ModelRuntime(capabilities = ModelCapabilities(images = media?.images == true, audio = media?.audio == true))
        return ProviderSelection(vendor, ModelProfile(DIRECT_CHAT_PROFILE, DIRECT_CHAT_VENDOR, model), runtime)
    }

    private fun ProviderUsage.forModel(model: String) = ChatTurnUsage(
        metadata = directChatUsageMetadata(model),
        promptTokens = inputTokens,
        completionTokens = outputTokens,
        totalTokens = totalTokens,
        reasoningTokens = reasoningTokens,
        cachedTokens = cachedInputTokens,
        cacheWriteTokens = cacheWriteInputTokens,
    )
}

/**
 * Reuses the direct profile routing for rows without provider-reported usage; a null model keeps
 * legacy no-model SSE turns out of the provider ledger.
 */
internal fun directChatUsageIdentity(model: String?): ChatTurnUsageMetadata? = model?.let(::directChatUsageMetadata)

private fun directChatUsageMetadata(model: String) = ChatTurnUsageMetadata(
    PROVIDER_ID,
    model,
    DIRECT_CHAT_PROFILE,
    ProviderProtocol.OPENAI_CHAT_COMPLETIONS.wireName,
)

private const val PROVIDER_ID = "custom"

internal fun mainProviderCredentials(store: suspend () -> CredentialStore?) = ProviderCredentialStore { ref ->
    if (!ref.key.startsWith("provider.chat.")) return@ProviderCredentialStore missingChatCredential()
    try {
        val secret = store()?.get(CredentialKey.of(ref.key)) ?: return@ProviderCredentialStore missingChatCredential()
        try {
            ProviderResult.Success(secret.use { ProviderCredential.fromBytes(it) })
        } finally {
            secret.close()
        }
    } catch (_: CredentialStoreException) {
        missingChatCredential()
    } catch (_: IllegalArgumentException) {
        missingChatCredential()
    }
}

private fun missingChatCredential() = ProviderResult.Failure(ProviderFailure(ProviderFailureCode.CREDENTIAL_UNAVAILABLE))
