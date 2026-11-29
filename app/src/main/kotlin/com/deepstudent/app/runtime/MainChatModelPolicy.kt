package com.deepstudent.app.runtime

import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.backend.context.ContextBudget
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.services.providers.api.ConfirmedModelSettings
import com.deepstudent.services.providers.api.ModelCapabilityDirectory
import com.deepstudent.services.providers.api.ModelCatalogQuery
import com.deepstudent.services.providers.api.ModelCatalogResult
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ProviderException
import com.deepstudent.services.providers.api.ProviderFailure
import com.deepstudent.services.providers.api.ProviderFailureCode
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderSelection
import com.deepstudent.services.providers.api.ResolvedModelCapability
import com.deepstudent.services.providers.api.TokenCountSource
import com.deepstudent.services.providers.api.TokenizerPort
import kotlinx.coroutines.CancellationException
import java.net.URI
import java.util.Locale

internal class MainChatModelPolicy(private val directory: ModelCapabilityDirectory, private val tokenizer: TokenizerPort) {
    fun requireModel(
        selection: ProviderSelection,
        confirmation: ChatModelConfirmation?,
        attachments: ChatAttachmentOptions?,
    ): MainChatModel = when (val result = resolve(selection, confirmation, attachments)) {
        is ProviderResult.Success -> result.value
        is ProviderResult.Failure -> throw ProviderException(result.failure)
        ProviderResult.Cancelled -> throw CancellationException("model resolution cancelled")
    }

    fun resolve(
        selection: ProviderSelection,
        confirmation: ChatModelConfirmation?,
        attachments: ChatAttachmentOptions? = null,
    ): ProviderResult<MainChatModel> {
        val explicit = confirmation?.takeIf { it.appliesTo(selection.vendor.baseUrl, selection.profile.model, attachments) }
        val runtime = selection.runtime
        val query = ModelCatalogQuery(
            selection.profile.copy(providerScope = selection.profile.providerScope ?: selection.vendor.providerType),
            runtime,
            confirmed = explicit?.let {
                ConfirmedModelSettings(it.window, runtime.capabilities.copy(images = it.images, audio = it.audio))
            },
            inputTokenLimit = explicit?.inputLimit,
        )
        return when (val result = directory.resolve(query)) {
            is ModelCatalogResult.Ready -> ProviderResult.Success(resolvedModel(selection, query.profile, result.model))

            is ModelCatalogResult.ConfirmationRequired -> ProviderResult.Failure(
                ProviderFailure(ProviderFailureCode.MODEL_CONFIRMATION_REQUIRED),
            )

            is ModelCatalogResult.BudgetExceeded -> ProviderResult.Failure(ProviderFailure(ProviderFailureCode.CONTEXT_WINDOW_EXCEEDED))

            ModelCatalogResult.Disabled -> ProviderResult.Failure(ProviderFailure(ProviderFailureCode.DISABLED))
        }
    }

    private fun resolvedModel(selection: ProviderSelection, profile: ModelProfile, model: ResolvedModelCapability): MainChatModel {
        val base = selection.runtime
        val runtime = base.copy(
            capabilities = model.capabilities,
            features = base.features.copy(reasoning = model.reasoning),
            contextWindow = model.window.tokens,
            parameters = base.parameters.copy(maxOutputTokens = model.maxOutputTokens),
        )
        val hint = profile.model.takeIf { usesDeclaredEncoding(profile, selection.vendor.baseUrl) }
        return MainChatModel(selection.copy(runtime = runtime), model.inputBudget, ModelContextCounter(tokenizer, hint))
    }

    private fun usesDeclaredEncoding(profile: ModelProfile, endpoint: String): Boolean {
        val family = profile.model.lowercase(Locale.ROOT)
        if (!OPENAI_FAMILY.containsMatchIn(family)) return false
        return profile.providerScope in OPENAI_SCOPES || runCatching {
            val url = URI(endpoint)
            url.scheme.equals("https", ignoreCase = true) && url.host.equals("api.openai.com", ignoreCase = true)
        }.getOrDefault(false)
    }

    private companion object {
        val OPENAI_FAMILY = Regex("^(?:gpt-(?:3\\.5|4o?|5)|o[134])(?:[.-]|$)")
        val OPENAI_SCOPES = setOf("openai", "openai_codex")
    }
}

internal class MainChatModel(val selection: ProviderSelection, val inputBudget: Int, val counter: ContextCompiler.Counters) {
    fun applyTo(budget: ContextBudget): ContextBudget =
        budget.copy(tokenBudget = minOf(budget.tokenBudget ?: Long.MAX_VALUE, inputBudget.toLong()))
}

private class ModelContextCounter(private val tokenizer: TokenizerPort, private val modelHint: String?) : ContextCompiler.Counters {
    private var lastSource: TokenCountSource? = null

    override suspend fun tokens(text: String): Int {
        val count = if (modelHint == null) tokenizer.estimateHeuristic(text) else tokenizer.count(text, modelHint)
        if (lastSource != TokenCountSource.SAMPLED) lastSource = count.source
        return Math.toIntExact(count.count)
    }

    override fun source(): TokenCountSource? = lastSource
}
