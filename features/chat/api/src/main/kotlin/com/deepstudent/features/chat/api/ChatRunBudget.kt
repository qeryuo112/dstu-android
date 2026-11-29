package com.deepstudent.features.chat.api

import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue

/** An explicit budget bound to one local task-tree root, not to an endpoint or model. */
data class ChatRunBudget(
    val rootId: String,
    val maxRounds: Long? = null,
    val maxCostMicrosUsd: Long? = null,
    val pricing: ChatTokenPricing? = null,
    val treeLimits: ChatTreeLimits = ChatTreeLimits(),
) {
    init {
        require(ROOT.matches(rootId)) { "invalid chat budget root" }
        require(maxRounds == null || maxRounds >= 0) { "invalid chat round limit" }
        require(maxCostMicrosUsd == null || maxCostMicrosUsd >= 0) { "invalid chat cost limit" }
    }

    companion object {
        private val ROOT = Regex("sess_[A-Za-z0-9._:-]{1,128}")
    }
}

data class ChatTreeLimits(val maxToolCalls: ULong = 200uL, val maxTokens: ULong = 2_000_000uL, val maxWallClockSecs: ULong = 1_800uL)

/** Caller-confirmed USD micros per million; absent cache discounts use the declared input rate. */
data class ChatTokenPricing(
    val inputMicrosPerMillion: Long,
    val outputMicrosPerMillion: Long,
    val cacheHitMicrosPerMillion: Long? = null,
    val cacheWriteMicrosPerMillion: Long? = null,
) {
    init {
        require(
            listOfNotNull(inputMicrosPerMillion, outputMicrosPerMillion, cacheHitMicrosPerMillion, cacheWriteMicrosPerMillion)
                .all { it >= 0 },
        ) { "invalid chat token pricing" }
    }
}

object ChatRunBudgetPayload {
    fun decode(value: JsonValue.Object): ChatRunBudget = ChatRunBudget(
        JsonFields.string(value, "rootId"),
        JsonFields.optionalInteger(value, "maxRounds"),
        JsonFields.optionalInteger(value, "maxCostMicrosUsd"),
        JsonFields.optionalObject(value, "pricing")?.let(::decodePricing),
        JsonFields.optionalObject(value, "treeLimits")?.let(::decodeTreeLimits) ?: ChatTreeLimits(),
    )

    fun encode(budget: ChatRunBudget): JsonValue.Object = JsonValue.Object.Builder().apply {
        put("rootId", budget.rootId)
        budget.maxRounds?.let { put("maxRounds", it) }
        budget.maxCostMicrosUsd?.let { put("maxCostMicrosUsd", it) }
        budget.pricing?.let { put("pricing", encodePricing(it)) }
        put("treeLimits", encodeTreeLimits(budget.treeLimits))
    }.build()

    fun decodeTreeLimits(value: JsonValue.Object) = ChatTreeLimits(
        value.readUnsigned("maxToolCalls"),
        value.readUnsigned("maxTokens"),
        value.readUnsigned("maxWallClockSecs"),
    )

    fun encodeTreeLimits(limits: ChatTreeLimits): JsonValue.Object = JsonValue.Object.Builder()
        .putUnsigned("maxToolCalls", limits.maxToolCalls)
        .putUnsigned("maxTokens", limits.maxTokens)
        .putUnsigned("maxWallClockSecs", limits.maxWallClockSecs).build()

    private fun decodePricing(value: JsonValue.Object) = ChatTokenPricing(
        JsonFields.integer(value, "inputMicrosPerMillion"),
        JsonFields.integer(value, "outputMicrosPerMillion"),
        JsonFields.optionalInteger(value, "cacheHitMicrosPerMillion"),
        JsonFields.optionalInteger(value, "cacheWriteMicrosPerMillion"),
    )

    private fun encodePricing(pricing: ChatTokenPricing): JsonValue.Object = JsonValue.Object.Builder().apply {
        put("inputMicrosPerMillion", pricing.inputMicrosPerMillion)
        put("outputMicrosPerMillion", pricing.outputMicrosPerMillion)
        pricing.cacheHitMicrosPerMillion?.let { put("cacheHitMicrosPerMillion", it) }
        pricing.cacheWriteMicrosPerMillion?.let { put("cacheWriteMicrosPerMillion", it) }
    }.build()
}

fun JsonValue.Object.readUnsigned(key: String): ULong = (this[key] as? JsonValue.Number)
    ?.takeIf { it.isIntegerLiteral() }?.literal?.toULongOrNull() ?: JsonFields.fieldError(key, "must be an unsigned 64-bit integer")

fun JsonValue.Object.Builder.putUnsigned(key: String, value: ULong): JsonValue.Object.Builder =
    put(key, JsonValue.Number.raw(value.toString()))
