package com.deepstudent.features.chat.backend.context

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonValue
import java.util.Collections

/** Inputs from the turn owner, before any request-local trimming. */
data class CompilerInputs(
    val turn: ContextTurn,
    val prompt: FrozenPrompt,
    val history: ContextHistory = ContextHistory(),
    val budget: ContextBudget = ContextBudget(),
    val correlationId: CorrelationId? = null,
    val attachedImages: Int = 0,
) {
    init {
        require(attachedImages >= 0)
    }

    internal fun freeze(): CompilerInputs = copy(
        prompt = prompt.copy(contextRefs = contextCopy(prompt.contextRefs)),
        history = history.copy(replay = history.replay.freeze(), tools = contextCopy(history.tools)),
    )

    override fun toString(): String = "CompilerInputs(redacted)"
}

data class ContextTurn(val sessionId: String, val userContent: String, val currentUserId: String, val currentAssistantId: String) {
    override fun toString(): String = "ContextTurn(redacted)"
}

/** Prompt owners supply the stable prefix and already formatted turn-local fragments. */
data class FrozenPrompt(
    val runtimeFacts: String,
    val contextRefs: List<InjectedContext.FormattedBlock> = emptyList(),
    val turnVolatile: String? = null,
    val stableSystem: String? = null,
) {
    override fun toString(): String = "FrozenPrompt(resources=${contextRefs.size})"
}

data class ContextHistory(
    val compaction: CompactionProjection.CompactionRecord? = null,
    val replay: ToolPairBuilder.ReplayMeta = ToolPairBuilder.ReplayMeta(),
    val microcompactAnchor: Microcompact.Anchor? = null,
    val tools: List<ContextToolDefinition> = emptyList(),
) {
    override fun toString(): String = "ContextHistory(tools=${tools.size})"
}

/** An ordered declaration for the request, not an execution approval. */
data class ContextToolDefinition(val name: String, val schema: JsonValue.Object) {
    override fun toString(): String = "ContextToolDefinition(redacted)"
}

data class ContextBudget(
    val imageBudget: Int = ImageBudget.DEFAULT_IMAGE_BUDGET,
    val historyImageBudget: Int = ImageBudget.DEFAULT_HISTORY_IMAGE_BUDGET,
    val tokenBudget: Long? = null,
) {
    init {
        require(imageBudget >= 0 && historyImageBudget >= 0)
        require(tokenBudget == null || tokenBudget >= 0)
    }
}

internal fun <T> contextCopy(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))

private fun ToolPairBuilder.ReplayMeta.freeze(): ToolPairBuilder.ReplayMeta = copy(
    llmContentByBlock = llmContentByBlock.toMap(),
    toolCallIdByBlock = toolCallIdByBlock.toMap(),
    roundTextByBlock = roundTextByBlock.toMap(),
    reasoningByCall = reasoningByCall.toMap(),
)
