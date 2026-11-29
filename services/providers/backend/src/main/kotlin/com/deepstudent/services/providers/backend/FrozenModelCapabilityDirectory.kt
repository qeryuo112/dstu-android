package com.deepstudent.services.providers.backend

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.providers.api.CatalogModelKind
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ModelCapabilityDirectory
import com.deepstudent.services.providers.api.ModelCatalogEvidence
import com.deepstudent.services.providers.api.ModelCatalogQuery
import com.deepstudent.services.providers.api.ModelCatalogResult
import com.deepstudent.services.providers.api.ModelCatalogStatus
import com.deepstudent.services.providers.api.ModelWindow
import com.deepstudent.services.providers.api.ModelWindowSource
import com.deepstudent.services.providers.api.ResolvedModelCapability
import java.util.Locale

/** Frozen data is projected offline; name-only inferred values are suggestions, not authorization. */
class FrozenModelCapabilityDirectory : ModelCapabilityDirectory {
    private val catalog get() = FROZEN

    val version: String get() = catalog.version
    val recordCount: Int get() = catalog.records.size

    override fun resolve(query: ModelCatalogQuery): ModelCatalogResult {
        if (!query.runtime.active) return ModelCatalogResult.Disabled
        val record = catalog.find(query)
        if (record?.evidence?.status == ModelCatalogStatus.DEPRECATED) return ModelCatalogResult.Disabled
        val evidence = record?.evidence ?: ModelCatalogEvidence(version, null, null, null)
        val window = window(query, record)
        val fallback = ModelCatalogResult.ConfirmationRequired(window, evidence)
        val flags = query.confirmed?.capabilities ?: record?.capabilities ?: return fallback
        if (query.confirmed == null && !verifiedWindow(evidence, window)) return fallback
        return withBudget(query, window, flags, record)
    }

    private fun verifiedWindow(evidence: ModelCatalogEvidence, window: ModelWindow): Boolean =
        evidence.status == ModelCatalogStatus.CONFIRMED && window.source in setOf(ModelWindowSource.REGISTRY, ModelWindowSource.USER)

    private fun window(query: ModelCatalogQuery, record: CatalogRecord?): ModelWindow {
        val configured = query.confirmed?.contextWindow ?: query.runtime.contextWindow
        if (configured != null) return ModelWindow(configured, ModelWindowSource.USER)
        record?.caps?.window?.let { return ModelWindow(it, ModelWindowSource.REGISTRY) }
        val rule = catalog.rules.firstOrNull { it.pattern.containsMatchIn("${query.profile.model} ${query.profile.label}") }
        if (rule != null) return ModelWindow(rule.window, ModelWindowSource.RULE)
        return ModelWindow(
            maxOf(DEFAULT_WINDOW, query.runtime.parameters.maxOutputTokens.toLong() * 4).coerceAtMost(MAX_WINDOW).toInt(),
            ModelWindowSource.DEFAULT,
        )
    }

    private fun withBudget(
        query: ModelCatalogQuery,
        window: ModelWindow,
        flags: ModelCapabilities,
        record: CatalogRecord?,
    ): ModelCatalogResult {
        val budget = ModelInputBudget.calculate(window.tokens, query, record?.caps?.output)
            ?: return ModelCatalogResult.BudgetExceeded(window)
        val evidence = record?.evidence ?: ModelCatalogEvidence(version, null, null, null)
        return ModelCatalogResult.Ready(
            ResolvedModelCapability(
                window,
                flags,
                query.runtime.reasoning.flags.isReasoning ?: record?.caps?.reasoning ?: query.runtime.isReasoning,
                evidence,
                budget.allowed,
                budget.reserve,
                budget.input,
            ),
        )
    }

    private companion object {
        const val DEFAULT_WINDOW = 100_000L
        const val MAX_WINDOW = 2_000_000L
        val FROZEN by lazy { CatalogData.load() }
    }
}

/** No advisory floor or user override can push a request above the confirmed window. */
private object ModelInputBudget {
    data class Budget(val allowed: Int, val reserve: Int, val input: Int)

    fun calculate(window: Int, query: ModelCatalogQuery, catalogOutput: Int?): Budget? {
        if (window !in 8_192..2_000_000) return null
        val requested = query.runtime.parameters.maxOutputTokens
        val allowed = minOf(requested, catalogOutput ?: requested, query.runtime.maxTokensLimit ?: requested)
        val reserve = maxOf(1_024, allowed)
        val headroom = maxOf(1_024, window * 8 / 100)
        val available = window - reserve - headroom
        if (available < 2_048 || allowed <= 0) return null
        val limit = query.inputTokenLimit ?: available
        if (limit !in 1..available) return null
        return Budget(allowed, reserve, limit)
    }
}

private class CatalogData(val version: String, val records: List<CatalogRecord>, val rules: List<WindowRule>) {
    fun find(query: ModelCatalogQuery): CatalogRecord? {
        val request = RecordLookup(query.profile.model, query.profile.providerScope, query.kind)
        return records.asSequence().mapNotNull { item -> request.rank(item)?.let { it to item } }.maxByOrNull { it.first }?.second
    }

    companion object {
        fun load(): CatalogData {
            val bytes = checkNotNull(CatalogData::class.java.getResourceAsStream("/tokenizer/model-capabilities.json")).use {
                it.readBytes()
            }
            check(Digests.sha256Hex(bytes) == EXPECTED_CATALOG_SHA) { "frozen capability directory failed verification" }
            val root = JsonValue.parseObject(bytes.decodeToString())
            val version = checkNotNull(root.string("version"))
            return CatalogData(
                version,
                root.objects("records").map { CatalogRecord.read(it, version) },
                root.objects("rules").map {
                    WindowRule(Regex(checkNotNull(it.string("pattern")), RegexOption.IGNORE_CASE), checkNotNull(it.int("window")))
                },
            )
        }

        private const val EXPECTED_CATALOG_SHA = "597087953025836d86416ba1b3e9ad5e05afce20f8e6615826f7fc1717ff2b09"
    }
}

private class RecordLookup(name: String, scope: String?, private val kind: CatalogModelKind) {
    private val normalized = name.normalize()
    private val scope = scope?.normalize()

    fun rank(record: CatalogRecord): Int? {
        if (record.kind != kind) return null
        val scoped = record.scope != null
        if (scoped && record.scope != scope) return null
        val score = nameScore(record) ?: return null
        return score + if (scoped) 40 else 0
    }

    private fun nameScore(record: CatalogRecord): Int? = when {
        record.providerId?.let(::matches) == true -> 500
        matches(record.id) -> 450
        record.alias?.let(::matches) == true -> 430
        else -> null
    }

    private fun matches(candidate: String): Boolean =
        normalized == candidate || normalized.endsWith("/$candidate") || normalized.endsWith(":$candidate")
}

private data class CatalogRecord(
    val id: String,
    val providerId: String?,
    val alias: String?,
    val scope: String?,
    val kind: CatalogModelKind,
    val evidence: ModelCatalogEvidence,
    val caps: CatalogFlags,
) {
    val capabilities get() = caps.capabilities

    companion object {
        fun read(value: JsonValue.Object, version: String) = CatalogRecord(
            id = checkNotNull(value.string("id")).normalize(),
            providerId = value.string("providerId")?.normalize(),
            alias = value.string("alias")?.normalize(),
            scope = value.string("scope")?.normalize(),
            kind = CatalogModelKind.valueOf(checkNotNull(value.string("kind")).uppercase(Locale.ROOT)),
            evidence = ModelCatalogEvidence(
                version,
                ModelCatalogStatus.valueOf(checkNotNull(value.string("status")).uppercase(Locale.ROOT)),
                value.string("source"),
                value.string("verifiedAt"),
            ),
            caps = CatalogFlags.read(value["flags"] as JsonValue.Object),
        )
    }
}

private data class CatalogFlags(val capabilities: ModelCapabilities?, val reasoning: Boolean, val window: Int?, val output: Int?) {
    companion object {
        fun read(value: JsonValue.Object): CatalogFlags = CatalogFlags(
            readModelCapabilities(value),
            value.flag("reasoning"),
            value.int("max_context_tokens"),
            value.int("max_output_tokens"),
        )

        private fun readModelCapabilities(value: JsonValue.Object): ModelCapabilities? {
            val text = value.flag("text")
            val images = value.flag("vision")
            val audio = value.flag("audio")
            val video = value.flag("video")
            if (!text && !images && !audio && !video) return null
            return ModelCapabilities(text = text, tools = value.flag("function_calling"), images = images, audio = audio, video = video)
        }
    }
}

private data class WindowRule(val pattern: Regex, val window: Int)
private fun String.normalize() = trim().lowercase(Locale.ROOT)
private fun JsonValue.Object.string(key: String) = (get(key) as? JsonValue.Text)?.value
private fun JsonValue.Object.int(key: String) = (get(key) as? JsonValue.Number)?.asLongOrNull()?.toInt()?.takeIf { it > 0 }
private fun JsonValue.Object.flag(key: String) = (get(key) as? JsonValue.Bool)?.value == true
private fun JsonValue.Object.objects(key: String) = (get(key) as JsonValue.Array).values.map { it as JsonValue.Object }
