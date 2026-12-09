package com.deepstudent.app.runtime.agent

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationRunScope
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.chat.backend.context.InjectedContext
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler

internal fun interface MainChatTurnSource {
    suspend fun capture(plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures
}

/** Captured by the trusted host before compilation and reused for all requests of the variant. */
internal class MainChatTurnFeatures(
    val projectInstructions: String? = null,
    additionalReferences: List<InjectedContext.FormattedBlock.Text> = emptyList(),
    scopedTools: List<MainScopedChatTool> = emptyList(),
) {
    val additionalReferences = additionalReferences.toList()
    val scopedTools = scopedTools.toList()

    init {
        require(this.additionalReferences.size <= MAX_ADDITIONAL_REFERENCES) { "too many turn references" }
        require(this.additionalReferences.sumOf { it.text.length.toLong() } <= MAX_ADDITIONAL_REFERENCE_CHARS) {
            "turn references exceed the text budget"
        }
    }

    companion object {
        val EMPTY = MainChatTurnFeatures()
        private const val MAX_ADDITIONAL_REFERENCES = 64
        private const val MAX_ADDITIONAL_REFERENCE_CHARS = 65_536
    }
}

internal class MainScopedChatTool private constructor(
    val descriptor: ToolDescriptor,
    val resourceKey: String?,
    val durationMillis: Long?,
    val trustedBinding: ToolBinding?,
    val review: ((JsonValue) -> String)?,
    val handler: (ChatGenerationRunScope) -> ToolHandler,
) {
    constructor(
        descriptor: ToolDescriptor,
        resourceKey: String,
        durationMillis: Long? = null,
        handler: (ChatGenerationRunScope) -> ToolHandler,
    ) : this(descriptor, resourceKey, durationMillis, null, null, handler)

    constructor(
        descriptor: ToolDescriptor,
        binding: ToolBinding,
        review: ((JsonValue) -> String)? = null,
        handler: (ChatGenerationRunScope) -> ToolHandler,
    ) : this(descriptor, binding.resourceKey, binding.durationMillis, binding, review, handler)
}
