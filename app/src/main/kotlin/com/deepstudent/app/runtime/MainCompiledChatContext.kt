package com.deepstudent.app.runtime

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ActiveChatCompaction
import com.deepstudent.features.chat.api.ChatContextHistory
import com.deepstudent.features.chat.api.ChatContextHistoryReader
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.features.chat.backend.context.AndroidRuntimeFacts
import com.deepstudent.features.chat.backend.context.ChatStablePrompt
import com.deepstudent.features.chat.backend.context.CompactionProjection
import com.deepstudent.features.chat.backend.context.CompiledContext
import com.deepstudent.features.chat.backend.context.CompilerInputs
import com.deepstudent.features.chat.backend.context.ContextBudget
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.backend.context.ContextCompilerCompileOutcome
import com.deepstudent.features.chat.backend.context.ContextHistory
import com.deepstudent.features.chat.backend.context.ContextMemorySources
import com.deepstudent.features.chat.backend.context.ContextToolDefinition
import com.deepstudent.features.chat.backend.context.ContextTurn
import com.deepstudent.features.chat.backend.context.FrozenPrompt
import com.deepstudent.features.chat.backend.context.InjectedContext
import com.deepstudent.services.providers.api.ProviderMediaKind
import com.deepstudent.services.providers.api.ProviderMediaTurn
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderNativeMessage
import com.deepstudent.services.providers.api.ProviderRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

internal data class MainTurnContext(
    val budget: ContextBudget = ContextBudget(),
    val references: List<InjectedContext.FormattedBlock> = emptyList(),
    val memorySources: List<String> = emptyList(),
    val features: MainChatTurnFeatures = MainChatTurnFeatures.EMPTY,
) {
    override fun toString(): String = "MainTurnContext(redacted)"
}

internal class MainCompiledChatContext(private val history: ChatContextHistoryReader, private val compiler: ContextCompiler) {
    suspend fun compile(
        turn: MainProviderTurn,
        turnId: String,
        current: ContextTurn = ContextTurn(turn.sessionId, turn.user.text, "", ""),
        model: MainChatModel? = null,
        media: ProviderMediaTurn? = null,
    ): MainCompiledTurn = compileCaptured(turn, turnId, current, model, media, history.capture(turn.sessionId))

    suspend fun compileCaptured(
        turn: MainProviderTurn,
        turnId: String,
        current: ContextTurn,
        model: MainChatModel?,
        media: ProviderMediaTurn?,
        captured: ChatContextHistory?,
    ): MainCompiledTurn = withContext(Dispatchers.Default) {
        val now = Instant.now()
        val snapshot = captured?.turn ?: emptyChat(turn.sessionId, now)
        val input = CompilerInputs(
            turn = current,
            prompt = frozenPrompt(turn, now),
            history = ContextHistory(
                compaction = captured?.compaction?.asCompilerRecord(),
                tools = turn.tools.map {
                    ContextToolDefinition(it.name, JsonValue.parseObject(it.inputSchemaJson))
                },
            ),
            budget = model?.applyTo(turn.context.budget) ?: turn.context.budget,
            correlationId = CorrelationId.parse(turnId),
            attachedImages = media?.parts.orEmpty().count { it.kind == ProviderMediaKind.IMAGE },
        )
        val requestCompiler = model?.let { compiler.using(it.counter) } ?: compiler
        MainCompiledTurn(captured?.turn?.conversation, requestCompiler.compile(snapshot, input))
    }

    private fun frozenPrompt(turn: MainProviderTurn, now: Instant) = FrozenPrompt(
        runtimeFacts = AndroidRuntimeFacts.freeze(turn.user.text, now, ZoneId.systemDefault()),
        contextRefs = turn.context.references + turn.context.features.additionalReferences +
            turn.user.nativeContent?.imageDataUrls.orEmpty().mapNotNull(::inputImage),
        turnVolatile = ContextMemorySources.format(turn.context.memorySources.toList()),
        stableSystem = ChatStablePrompt.withProjectInstructions(turn.context.features.projectInstructions),
    )

    private fun inputImage(url: String): InjectedContext.FormattedBlock.Image? {
        val mime = url.substringBefore(',').removePrefix("data:").removeSuffix(";base64")
        val bytes = url.substringAfter(',', "")
        if (!mime.startsWith("image/") || bytes.isEmpty()) return null
        return InjectedContext.FormattedBlock.Image(mime, bytes)
    }

    private fun emptyChat(sessionId: String, now: Instant): TurnSnapshot = TurnSnapshot.freeze(
        ChatConversation(ChatSession(sessionId, "general_chat", now.toString(), now.toString()), emptyList(), emptyList()),
    )

    private fun ActiveChatCompaction.asCompilerRecord() =
        CompactionProjection.CompactionRecord(id, summaryMessageId, null, tailStartMessageId, rangeEndMessageId)
}

internal class MainCompiledTurn(val existing: ChatConversation?, private val context: CompiledContext) {
    val fits: Boolean get() = context.outcome != ContextCompilerCompileOutcome.ContextWindowExceeded
    val estimatedInputTokens: Long get() = context.diagnostics.estimatedTokens

    fun messages(media: ProviderMediaTurn? = null): List<ProviderMessage> = buildList {
        context.stableSystem?.let { add(ProviderMessage(ProviderRole.SYSTEM, it)) }
        val projection = MainCompiledProviderProjection(existing)
        context.history.mapTo(this, projection::message)
        val user = projection.message(context.currentUserMessage)
        val prepared = if (media == null) {
            user
        } else {
            user.copy(
                nativeContent = (user.nativeContent ?: ProviderNativeMessage()).copy(media = media),
            )
        }
        add(prepared)
    }
}
