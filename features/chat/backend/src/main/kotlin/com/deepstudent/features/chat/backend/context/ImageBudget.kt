package com.deepstudent.features.chat.backend.context

/**
 * pipeline/context_compiler/images.rs — deterministic image budgeting. Frozen
 * desktop host/plugins/chat-pipeline/src/images.ts: current-turn and pinned
 * images win, followed by recent turns and retrieval hits; history has an
 * independent ceiling so a long conversation cannot crowd out the current
 * turn. Dropped slots keep their original references (placeholders note the
 * drop); nothing is destroyed.
 */
object ImageBudget {

    const val DEFAULT_IMAGE_BUDGET = 8
    const val DEFAULT_HISTORY_IMAGE_BUDGET = 4

    data class Candidate(
        val messageIndex: Int,
        val imageIndex: Int,
        val turnIndex: Int,
        val isCurrentTurn: Boolean,
        val pinned: Boolean,
        val retrievalHit: Boolean,
    )

    /** Stable key for the `(message_index, image_index)` slots Rust keeps in a HashSet. */
    fun slotKey(messageIndex: Int, imageIndex: Int): String = "$messageIndex:$imageIndex"

    /** Message-shape projection of a runtime image slot. */
    data class RuntimeImage(
        val messageIndex: Int,
        val imageIndex: Int,
        val turnIndex: Int,
        val isCurrentTurn: Boolean,
        val imageId: String,
        val mimeType: String,
        val base64: String,
    ) {
        /** Budget flags ride the canonical ref, not the payload row. */
        var pinned: Boolean = false
            internal set
        var retrievalHit: Boolean = false
            internal set
    }

    private fun compareCandidates(a: Candidate, b: Candidate): Int {
        if (a.isCurrentTurn != b.isCurrentTurn) return if (a.isCurrentTurn) -1 else 1
        if (a.pinned != b.pinned) return if (a.pinned) -1 else 1
        if (a.turnIndex != b.turnIndex) return b.turnIndex - a.turnIndex
        if (a.retrievalHit != b.retrievalHit) return if (a.retrievalHit) -1 else 1
        if (a.messageIndex != b.messageIndex) return a.messageIndex - b.messageIndex
        return a.imageIndex - b.imageIndex
    }

    /** Selects image slots deterministically. */
    fun selectWithBudget(candidates: List<Candidate>, totalBudget: Int, historyBudget: Int): Set<String> {
        val ranked = candidates.sortedWith(::compareCandidates)
        val selected = LinkedHashSet<String>()
        var historyCount = 0
        for (candidate in ranked) {
            if (selected.size >= totalBudget) break
            if (!candidate.isCurrentTurn) {
                if (historyCount >= historyBudget) continue
                historyCount += 1
            }
            selected.add(slotKey(candidate.messageIndex, candidate.imageIndex))
        }
        return selected
    }

    /**
     * images.ts collectRuntimeImages: images come from multimodal parts or the
     * legacy image list; canonical refs override the fallback descriptors in
     * order, missing refs fall back to generated ids (never execute anything).
     */
    fun collectRuntimeImages(
        messages: List<LegacyChatMessage>,
        currentIndex: Int,
        currentCanonical: List<CanonicalContentPart>,
    ): List<RuntimeImage> {
        val currentRefs = imageRefs(currentCanonical)
        val result = mutableListOf<RuntimeImage>()
        messages.forEachIndexed { messageIndex, message ->
            val refs = refsFor(messageIndex, currentIndex, message, currentRefs)
            result.addAll(collectFromRow(message, messageIndex, currentIndex, refs))
        }
        return result
    }

    private fun refsFor(
        messageIndex: Int,
        currentIndex: Int,
        message: LegacyChatMessage,
        currentRefs: List<RefDescriptor>,
    ): List<RefDescriptor> = if (messageIndex == currentIndex) {
        currentRefs
    } else {
        imageRefs(message.metadata?.canonicalContent.orEmpty())
    }

    private fun collectFromRow(
        message: LegacyChatMessage,
        messageIndex: Int,
        currentIndex: Int,
        refs: List<RefDescriptor>,
    ): List<RuntimeImage> {
        val parts = message.attachments.multimodalContent
        if (parts != null) return collectMultimodal(parts, messageIndex, currentIndex, refs)
        return collectLegacy(message.attachments.imageBase64, messageIndex, currentIndex, refs)
    }

    private fun collectMultimodal(
        parts: List<MultimodalContentPart>,
        messageIndex: Int,
        currentIndex: Int,
        refs: List<RefDescriptor>,
    ): List<RuntimeImage> {
        val result = mutableListOf<RuntimeImage>()
        var imageIndex = 0
        for (part in parts) {
            val image = part as? MultimodalContentPart.ImageUrl ?: continue
            val descriptor = refs.getOrNull(imageIndex) ?: fallback(messageIndex, currentIndex, imageIndex)
            result.add(image.toRuntimeImage(messageIndex, currentIndex, imageIndex, descriptor))
            imageIndex += 1
        }
        return result
    }

    private fun collectLegacy(legacy: List<String>?, messageIndex: Int, currentIndex: Int, refs: List<RefDescriptor>): List<RuntimeImage> {
        legacy ?: return emptyList()
        val result = mutableListOf<RuntimeImage>()
        legacy.forEachIndexed { imageIndex, base64 ->
            val descriptor = refs.getOrNull(imageIndex) ?: fallback(messageIndex, currentIndex, imageIndex)
            result.add(
                RuntimeImage(
                    messageIndex = messageIndex,
                    imageIndex = imageIndex,
                    turnIndex = messageIndex,
                    isCurrentTurn = messageIndex == currentIndex,
                    imageId = descriptor.imageId,
                    mimeType = "image/jpeg",
                    base64 = base64,
                ).apply {
                    pinned = descriptor.pinned
                    retrievalHit = descriptor.retrievalHit
                },
            )
        }
        return result
    }

    private fun MultimodalContentPart.ImageUrl.toRuntimeImage(
        messageIndex: Int,
        currentIndex: Int,
        imageIndex: Int,
        descriptor: RefDescriptor,
    ): RuntimeImage = RuntimeImage(
        messageIndex = messageIndex,
        imageIndex = imageIndex,
        turnIndex = messageIndex,
        isCurrentTurn = messageIndex == currentIndex,
        imageId = descriptor.imageId,
        mimeType = mediaType,
        base64 = base64,
    ).apply {
        pinned = descriptor.pinned
        retrievalHit = descriptor.retrievalHit
    }

    private fun fallback(messageIndex: Int, currentIndex: Int, imageIndex: Int): RefDescriptor {
        val id = if (messageIndex == currentIndex) {
            "current:image:$imageIndex"
        } else {
            "history:$messageIndex:image:$imageIndex"
        }
        return RefDescriptor(id, false, false)
    }

    private data class RefDescriptor(val imageId: String, val pinned: Boolean, val retrievalHit: Boolean)

    private fun imageRefs(canonical: List<CanonicalContentPart>): List<RefDescriptor> = canonical.mapNotNull { part ->
        when (part) {
            is CanonicalContentPart.ImageRef ->
                RefDescriptor(part.imageId, part.pinned, part.retrievalHit)

            else -> null
        }
    }

    /** Dropped images leave a placeholder text note instead of vanishing. */
    fun droppedImageNote(dropped: Int): String = "[$dropped 张较早图片因上下文图片预算未重复发送，原始引用仍保留。]"
}
