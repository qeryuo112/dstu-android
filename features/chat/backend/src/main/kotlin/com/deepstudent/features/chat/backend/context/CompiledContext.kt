package com.deepstudent.features.chat.backend.context

/**
 * Compiled request projection and the trim ledger (S3.12 ContextCompiler
 * outputs). Immutable; lists are unmodifiable. All toStrings stay redacted:
 * counts and owners, never payload bytes or user text.
 */
data class CompiledContext(
    val stableSystem: String?,
    val history: List<LegacyChatMessage>,
    val currentUserMessage: LegacyChatMessage,
    val tools: List<ContextToolDefinition>,
    val outcome: ContextCompilerCompileOutcome,
    val trims: ContextTrims,
    val diagnostics: CompilerDiagnostics,
) {
    override fun toString(): String = "CompiledContext(outcome=$outcome, $diagnostics, trims=$trims)"
}

/**
 * Per-source trim ledger: sources and results, never payload bytes. Mutable
 * during compile (single-owner accumulation), frozen into the result.
 */
data class ContextTrims(
    val imageSources: List<ImageTrim> = emptyList(),
    val microcompactSources: List<MicrocompactTrim> = emptyList(),
    val summaryApplied: Boolean = false,
    val rawHistoryFallback: Boolean = false,
    val toolChainRepaired: Boolean = false,
    val summarizedMessageIds: List<String> = emptyList(),
) {
    override fun toString(): String = "images=${imageSources.size},microcompact=${microcompactSources.size}," +
        "summary=$summaryApplied,fallback=$rawHistoryFallback,repaired=$toolChainRepaired"

    /** Image slot dropped from the request projection; reference survives. */
    data class ImageTrim(val messageIndex: Int, val imageIndex: Int, val imageId: String, val reason: Reason) {
        enum class Reason { BUDGET }
    }

    /** Replaced old tool output with its original token count. */
    data class MicrocompactTrim(val messageIndex: Int, val callId: String, val toolName: String, val originalTokens: Int) {
        override fun toString(): String = "MicrocompactTrim(messageIndex=$messageIndex, toolName=$toolName, originalTokens=$originalTokens)"
    }
}

/** Structured, redacted diagnostics: owners, counts, durations — no text. */
data class CompilerDiagnostics(
    val historyRows: Int,
    val microcompactedOutputs: Int,
    val imageSlotsTotal: Int,
    val imageSlotsSelected: Int,
    val estimatedTokens: Long,
    val replayedToolDefinitionCount: Int,
)

object CompilerOwner {
    const val OWNER = "features/chat/backend/context"
    const val STAGE = "context.compile"
}

/** Single-owner mutable accumulation during one compile. */
internal class CompileLedger {
    val imageSources = mutableListOf<ContextTrims.ImageTrim>()
    val microcompactSources = mutableListOf<ContextTrims.MicrocompactTrim>()
    var summaryApplied: Boolean = false
    var rawHistoryFallback: Boolean = false
    var toolChainRepaired: Boolean = false
    var summarizedIds: List<String> = emptyList()

    fun frozen(): ContextTrims = ContextTrims(
        imageSources = contextCopy(imageSources),
        microcompactSources = contextCopy(microcompactSources),
        summaryApplied = summaryApplied,
        rawHistoryFallback = rawHistoryFallback,
        toolChainRepaired = toolChainRepaired,
        summarizedMessageIds = contextCopy(summarizedIds),
    )
}
