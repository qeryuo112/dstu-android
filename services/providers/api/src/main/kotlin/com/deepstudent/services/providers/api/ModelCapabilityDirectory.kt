package com.deepstudent.services.providers.api

/** Keep the generation, embeddings, reranking and speech-to-text namespaces separate. */
enum class CatalogModelKind { CHAT, EMBEDDING, RERANK, ASR }

enum class ModelWindowSource { USER, REGISTRY, RULE, DEFAULT }

enum class ModelCatalogStatus { CONFIRMED, INFERRED, DEPRECATED }

/** Explicit configuration acknowledges the window and capability flags for an unverified model. */
data class ConfirmedModelSettings(val contextWindow: Int, val capabilities: ModelCapabilities) {
    init {
        require(contextWindow in 8_192..2_000_000) { "invalid configured context window" }
    }
}

data class ModelCatalogQuery(
    val profile: ModelProfile,
    val runtime: ModelRuntime,
    val kind: CatalogModelKind = CatalogModelKind.CHAT,
    val confirmed: ConfirmedModelSettings? = null,
    val inputTokenLimit: Int? = null,
) {
    override fun toString(): String = "ModelCatalogQuery(kind=$kind, hasConfirmation=${confirmed != null})"
}

data class ModelWindow(val tokens: Int, val source: ModelWindowSource)

data class ModelCatalogEvidence(val version: String, val status: ModelCatalogStatus?, val sourceUrl: String?, val verifiedAt: String?)

data class ResolvedModelCapability(
    val window: ModelWindow,
    val capabilities: ModelCapabilities,
    val reasoning: Boolean,
    val evidence: ModelCatalogEvidence,
    val maxOutputTokens: Int,
    val reservedOutputTokens: Int,
    val inputBudget: Int,
)

sealed interface ModelCatalogResult {
    data class Ready(val model: ResolvedModelCapability) : ModelCatalogResult
    data class ConfirmationRequired(val suggested: ModelWindow, val evidence: ModelCatalogEvidence) : ModelCatalogResult
    data class BudgetExceeded(val window: ModelWindow) : ModelCatalogResult
    data object Disabled : ModelCatalogResult
}

fun interface ModelCapabilityDirectory {
    fun resolve(query: ModelCatalogQuery): ModelCatalogResult
}
