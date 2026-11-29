package com.deepstudent.features.chat.backend.context

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.services.providers.api.TokenCountSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * S3.12 pure Kotlin context compiler over an already-frozen immutable
 * [TurnSnapshot]. Frozen desktop counterpart:
 * host/plugins/chat-pipeline/src/context-compiler.ts (compileFrozenContext) +
 * execute.ts buildSystemPrompt split. See [CompilerInputs] for caller-frozen
 * inputs and [CompilerDiagnostics] for the redacted diagnostic surface.
 */
class ContextCompiler(
    private val counters: Counters = Counters { TokenEstimate.estimateTokens(it) },
    private val logger: Logger = NoopLogger,
) {
    fun interface Counters {
        suspend fun tokens(text: String): Int
        fun source(): TokenCountSource? = null
    }

    fun using(counter: Counters): ContextCompiler = ContextCompiler(counter, logger)

    suspend fun compile(snapshot: TurnSnapshot, inputs: CompilerInputs): CompiledContext {
        val started = System.nanoTime()
        try {
            ensureActive()
            require(snapshot.conversation.session.id == inputs.turn.sessionId) { "context session mismatch" }
            val result = compileFrozen(snapshot, inputs.freeze())
            ensureActive()
            record(result.outcome.name, started, inputs.correlationId, result.diagnostics)
            return result
        } catch (cancellation: CancellationException) {
            record("cancelled", started, inputs.correlationId)
            throw cancellation
        } catch (failure: Exception) {
            record("failed", started, inputs.correlationId)
            throw failure
        }
    }

    private suspend fun compileFrozen(snapshot: TurnSnapshot, inputs: CompilerInputs): CompiledContext {
        val ledger = CompileLedger()
        val projected = projectHistory(snapshot, inputs, ledger)
        val compacted = microcompactRows(projected, inputs, ledger)
        val current = currentUser(inputs)
        val scan = scanImageSlots(compacted, current, inputs, ledger)
        val estimated = estimateTokens(scan, inputs)
        val outcome = decideOutcome(estimated, inputs, ledger)
        return CompiledContext(
            stableSystem = inputs.prompt.stableSystem,
            history = contextCopy(scan.rows),
            currentUserMessage = scan.current,
            tools = inputs.history.tools,
            outcome = outcome,
            trims = ledger.frozen(),
            diagnostics = CompilerDiagnostics(
                historyRows = scan.rows.size,
                microcompactedOutputs = ledger.microcompactSources.size,
                imageSlotsTotal = scan.totalSlots,
                imageSlotsSelected = scan.selectedCount,
                estimatedTokens = estimated,
                replayedToolDefinitionCount = inputs.history.tools.size,
            ),
        )
    }

    private fun currentUser(inputs: CompilerInputs): LegacyChatMessage {
        val prompt = inputs.prompt
        val raw = inputs.turn.userContent
        val combined = InjectedContext.combineUserContent(raw, prompt.runtimeFacts, prompt.contextRefs, prompt.turnVolatile)
        val parts = if (combined.images.isEmpty()) null else orderedParts(raw, prompt)
        return makeEmptyMessage("user", combined.text).copy(attachments = MessageAttachments(multimodalContent = parts))
    }

    private fun orderedParts(raw: String, prompt: FrozenPrompt): List<MultimodalContentPart> = buildList {
        InjectedContext.buildUserQueryBlock(raw)?.let { add(textPart(it)) }
        val blocks = InjectedContext.buildInjectedContextBlocks(prompt.runtimeFacts, prompt.contextRefs, prompt.turnVolatile)
        if (blocks.isEmpty()) return@buildList
        add(textPart("<injected_context>"))
        for (block in blocks) {
            add(
                when (block) {
                    is InjectedContext.FormattedBlock.Text -> textPart(block.text)
                    is InjectedContext.FormattedBlock.Image -> imagePart(block.mediaType, block.base64)
                },
            )
        }
        add(textPart("</injected_context>"))
    }

    /** Stage 1: ordered history projection with current IDs excluded. */
    private suspend fun projectHistory(snapshot: TurnSnapshot, inputs: CompilerInputs, ledger: CompileLedger): List<LegacyChatMessage> {
        val conversation = snapshot.conversation
        val blocksByMessage = conversation.blocks.groupBy { it.messageId }
        val messagesById = conversation.messages.associateBy { it.id }
        val ids = historyIds(conversation, inputs.turn)
        val compaction = inputs.history.compaction
        val view = HistoryProjection.compactionView(compaction, { summaryText(blocksByMessage, it) }, ids)
        val rows = mutableListOf<LegacyChatMessage>()
        if (view.summary != null) rows.add(view.summary)
        for (id in view.ids) {
            ensureActive()
            val message = messagesById[id] ?: continue
            val blocks = blocksByMessage[id].orEmpty().filter { it.storage.deletedAt == null }.sortedBy { it.blockIndex }
            HistoryProjection.projectMessage(
                message,
                ToolPairBuilder.filterBlocksForActiveVariant(message, blocks),
                inputs.history.replay,
                rows,
            )
        }
        ledger.summaryApplied = view.summary != null
        ledger.rawHistoryFallback = compaction != null && view.summary == null
        if (ledger.summaryApplied) ledger.summarizedIds = ids.filterNot(view.ids.toHashSet()::contains)
        return rows
    }

    private fun historyIds(conversation: ChatConversation, turn: ContextTurn): List<String> {
        val excluded = conversation.blocks.filter {
            it.type == "compaction_summary"
        }.mapTo(hashSetOf(turn.currentUserId, turn.currentAssistantId)) {
            it.messageId
        }
        return conversation.messages.filter { it.storage.deletedAt == null && it.id !in excluded }.map { it.id }
    }

    /** Broken chains are repaired before microcompact, mirroring the desktop loader. */
    private suspend fun microcompactRows(
        rows: List<LegacyChatMessage>,
        inputs: CompilerInputs,
        ledger: CompileLedger,
    ): List<LegacyChatMessage> {
        var current = rows
        if (!Microcompact.validateToolChain(current)) {
            ensureActive()
            val (repaired, _) = Microcompact.repairToolChain(current)
            current = repaired
            ledger.toolChainRepaired = true
        }
        val history = inputs.history
        val batch = Microcompact.batchEligibleTurns(current)
        val (_, eligible) = Microcompact.advanceAnchor(history.microcompactAnchor, history.compaction?.id, batch)
        val context = currentCoroutineContext()
        val replaced = Microcompact.microcompactOldToolOutputs(current, eligible) { text ->
            context.ensureActive()
            TokenEstimate.estimateTokens(text)
        }
        val names = current.mapNotNull { it.toolCall }.associate { it.id to it.toolName }
        for (replacement in replaced.replacements) {
            val result = checkNotNull(current[replacement.messageIndex].toolResult)
            ledger.microcompactSources += ContextTrims.MicrocompactTrim(
                replacement.messageIndex,
                result.callId,
                names[result.callId] ?: "unknown",
                replacement.originalTokens,
            )
        }
        return replaced.rows
    }

    /** Stage 3: image slots over compiled history + current row, budget applied. */
    private suspend fun scanImageSlots(
        history: List<LegacyChatMessage>,
        current: LegacyChatMessage,
        inputs: CompilerInputs,
        ledger: CompileLedger,
    ): ImageScan {
        ensureActive()
        val currentIndex = history.size
        val slots = ImageBudget.collectRuntimeImages(
            history + listOf(current),
            currentIndex,
            currentCanonical(inputs),
        )
        val selected = ImageBudget.selectWithBudget(
            slots.map { it.toCandidate() },
            inputs.budget.imageBudget,
            inputs.budget.historyImageBudget,
        )
        val allRows = ImagePayloadTrimmer.dropUnselected(history + current, selected)
        recordImageTrims(slots, selected, ledger)
        ensureActive()
        return ImageScan(allRows.dropLast(1), allRows.last(), slots.size, selected.size)
    }

    private fun ImageBudget.RuntimeImage.toCandidate() = ImageBudget.Candidate(
        messageIndex,
        imageIndex,
        turnIndex,
        isCurrentTurn,
        pinned,
        retrievalHit,
    )

    private fun currentCanonical(inputs: CompilerInputs): List<CanonicalContentPart> =
        inputs.prompt.contextRefs.mapIndexedNotNull { index, block ->
            (block as? InjectedContext.FormattedBlock.Image)?.let {
                CanonicalContentPart.ImageRef(imageId = "current:$index", mimeType = it.mediaType)
            }
        }

    private fun recordImageTrims(slots: List<ImageBudget.RuntimeImage>, selected: Set<String>, ledger: CompileLedger) {
        for (image in slots) {
            if (ImageBudget.slotKey(image.messageIndex, image.imageIndex) in selected) continue
            ledger.imageSources.add(
                ContextTrims.ImageTrim(
                    image.messageIndex,
                    image.imageIndex,
                    image.imageId,
                    ContextTrims.ImageTrim.Reason.BUDGET,
                ),
            )
        }
    }

    private suspend fun estimateTokens(scan: ImageScan, inputs: CompilerInputs): Long {
        var total = (scan.selectedCount.toLong() + inputs.attachedImages) * TOKENS_PER_IMAGE
        for (row in scan.rows + scan.current) total += countRow(row)
        inputs.prompt.stableSystem?.let { total += count(it) }
        for (tool in inputs.history.tools) total += count(tool.name) + count(tool.schema.literal())
        return total
    }

    private suspend fun countRow(row: LegacyChatMessage): Long {
        val parts = row.attachments.multimodalContent
        var total = if (parts == null) count(row.content) else countMultipartText(parts)
        row.header.thinkingContent?.let { total += count(it) }
        row.toolCall?.let { total += count(it.toolName) + count(it.argsJson.literal()) }
        return total
    }

    private suspend fun countMultipartText(parts: List<MultimodalContentPart>): Long {
        var total = 0L
        for (part in parts) if (part is MultimodalContentPart.Text) total += count(part.text)
        return total
    }

    private suspend fun count(text: String): Long {
        ensureActive()
        return counters.tokens(text).also { require(it >= 0) { "negative context count" } }.toLong()
    }

    private fun record(outcome: String, started: Long, correlationId: CorrelationId?, diagnostics: CompilerDiagnostics? = null) {
        val fields = JsonValue.Object.Builder().put("owner", CompilerOwner.OWNER)
            .put("stage", CompilerOwner.STAGE).put("outcome", outcome)
            .put("duration_ms", (System.nanoTime() - started) / 1_000_000)
        diagnostics?.let {
            fields.put("history_rows", it.historyRows).put("images", it.imageSlotsSelected)
                .put("microcompacted", it.microcompactedOutputs).put("estimated_tokens", it.estimatedTokens)
        }
        counters.source()?.let { fields.put("text_count_source", it.wireName) }
        runCatching { logger.log(LogRecord(LogLevel.INFO, "chat.context.compile", correlationId = correlationId, fields = fields.build())) }
    }

    private fun decideOutcome(estimated: Long, inputs: CompilerInputs, ledger: CompileLedger): ContextCompilerCompileOutcome = when {
        inputs.budget.tokenBudget?.let { estimated > it } == true -> ContextCompilerCompileOutcome.ContextWindowExceeded
        ledger.rawHistoryFallback -> ContextCompilerCompileOutcome.RawHistoryFallback
        else -> ContextCompilerCompileOutcome.Ok
    }

    private fun summaryText(blocksByMessage: Map<String, List<ChatBlock>>, messageId: String): String? =
        blocksByMessage[messageId]?.firstOrNull { it.type == "compaction_summary" && it.storage.deletedAt == null }?.details?.content

    private data class ImageScan(
        /** History rows after payload removal; the current row is separate. */
        val rows: List<LegacyChatMessage>,
        /** Current user row after payload removal. */
        val current: LegacyChatMessage,
        val totalSlots: Int,
        val selectedCount: Int,
    )

    private companion object {
        const val TOKENS_PER_IMAGE = 8_192
    }
}

/** Structured-cancellation checkpoint: throws on an already-cancelled caller. */
internal suspend fun ensureActive() {
    currentCoroutineContext().ensureActive()
}
