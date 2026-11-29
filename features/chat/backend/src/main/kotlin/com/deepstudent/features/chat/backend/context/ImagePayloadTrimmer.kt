package com.deepstudent.features.chat.backend.context

/** Removes only request payloads; canonical source references remain on the projected row. */
internal object ImagePayloadTrimmer {
    fun dropUnselected(rows: List<LegacyChatMessage>, selected: Set<String>): List<LegacyChatMessage> =
        rows.mapIndexed { index, row -> trim(row, index, selected) }

    private fun trim(row: LegacyChatMessage, index: Int, selected: Set<String>): LegacyChatMessage {
        val original = row.attachments.multimodalContent ?: legacyParts(row) ?: return row
        var slot = 0
        var dropped = 0
        val retained = original.filter { part ->
            val keep = part !is MultimodalContentPart.ImageUrl || ImageBudget.slotKey(index, slot++) in selected
            if (!keep) dropped++
            keep
        }
        val parts = if (dropped == 0) retained else retained + textPart(ImageBudget.droppedImageNote(dropped))
        return row.copy(attachments = row.attachments.copy(imageBase64 = null, multimodalContent = contextCopy(parts)))
    }

    private fun legacyParts(row: LegacyChatMessage): List<MultimodalContentPart>? =
        row.attachments.imageBase64?.let { images -> listOf(textPart(row.content)) + images.map { imagePart("image/jpeg", it) } }
}
