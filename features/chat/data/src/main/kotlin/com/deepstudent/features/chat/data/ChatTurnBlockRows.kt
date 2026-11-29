package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.BlockTiming
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnBlockKind
import com.deepstudent.features.chat.api.ChatTurnIds
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import java.time.Instant

/** One persisted block row in first-appearance order for the current assistant generation. */
internal data class TurnBlockRow(val id: String, val type: String, val status: String, val content: String?, val error: String?)

/** Ordered rows of one assistant message, isolated to the owning session. */
internal fun readTurnBlockRows(scope: SqlReadOperations, assistantId: String, sessionId: String): List<TurnBlockRow> = scope.query(
    """SELECT b.id,b.block_type,b.status,b.content,b.error FROM chat_v2_blocks b
        JOIN chat_v2_messages m ON m.id=b.message_id
        WHERE m.id=? AND m.session_id=? ORDER BY b.block_index ASC,b.id ASC
    """.trimIndent(),
    listOf(text(assistantId), text(sessionId)),
) { row ->
    TurnBlockRow(
        id = row.text(0),
        type = row.text(1),
        status = row.text(2),
        content = if (row.isNull(3)) null else row.text(3),
        error = if (row.isNull(4)) null else row.text(4),
    )
}

/** The persisted id of one visible block: index 0 keeps the turn anchor, later blocks keep caller ids. */
internal fun turnBlockId(ids: ChatTurnIds, block: ChatTurnBlock, index: Int): String = if (index == 0) ids.blockId else block.id

/** Shared block type for one visible block kind. */
internal fun turnBlockType(block: ChatTurnBlock): String = when (block.kind) {
    ChatTurnBlockKind.CONTENT -> "content"
    ChatTurnBlockKind.THINKING -> "thinking"
}

/** Message block id list in persistent order; an empty visible list keeps the begin-time anchor. */
internal fun turnBlockIds(ids: ChatTurnIds, blocks: List<ChatTurnBlock>): List<String> =
    if (blocks.isEmpty()) listOf(ids.blockId) else blocks.mapIndexed { index, block -> turnBlockId(ids, block, index) }

internal fun SqlOperations.turnBlockStartedAt(blockId: String): Long? =
    query("SELECT started_at FROM chat_v2_blocks WHERE id=?", listOf(text(blockId))) {
        if (it.isNull(0)) null else it.long(0)
    }.singleOrNull()

internal fun SqlOperations.turnBlockFirstChunkAt(blockId: String): Long? =
    query("SELECT first_chunk_at FROM chat_v2_blocks WHERE id=?", listOf(text(blockId))) {
        if (it.isNull(0)) null else it.long(0)
    }.singleOrNull()

private fun SqlOperations.turnBlockTypeOf(blockId: String): String =
    query("SELECT block_type FROM chat_v2_blocks WHERE id=?", listOf(text(blockId))) { it.text(0) }.singleOrNull()
        ?: "content"

/** Upserts the changed live block; its committed start is kept and only the newest first chunk is added. */
internal fun SqlOperations.putRunningTurnBlock(
    ids: ChatTurnIds,
    sessionId: String,
    block: ChatTurnBlock,
    index: Int,
    firstChunkAt: Long?,
    at: Long,
) {
    val blockId = turnBlockId(ids, block, index)
    putBlock(
        ChatBlock(
            blockId,
            ids.assistantId,
            turnBlockType(block),
            "running",
            index.toLong(),
            BlockDetails(content = block.text),
            BlockTiming(startedAt = turnBlockStartedAt(blockId) ?: at, firstChunkAt = firstChunkAt),
        ),
        sessionId,
    )
}

/** Settles one visible block at the turn end, preserving its committed start and first chunk. */
internal fun SqlOperations.putTerminalTurnBlock(
    ids: ChatTurnIds,
    sessionId: String,
    block: ChatTurnBlock,
    index: Int,
    status: String,
    error: String?,
    endedAt: Long,
) {
    val blockId = turnBlockId(ids, block, index)
    putBlock(
        ChatBlock(
            blockId,
            ids.assistantId,
            turnBlockType(block),
            status,
            index.toLong(),
            BlockDetails(content = block.text, error = error),
            BlockTiming(
                startedAt = turnBlockStartedAt(blockId) ?: endedAt,
                endedAt = endedAt,
                firstChunkAt = turnBlockFirstChunkAt(blockId),
            ),
        ),
        sessionId,
    )
}

/**
 * An empty visible list at turn end reuses the begin-time placeholder: state and timing move,
 * content and block type stay exactly as committed.
 */
internal fun SqlOperations.settleEmptyTurnAnchor(ids: ChatTurnIds, sessionId: String, status: String, error: String?, endedAt: Long) {
    putBlock(
        ChatBlock(
            ids.blockId,
            ids.assistantId,
            turnBlockTypeOf(ids.blockId),
            status,
            0,
            BlockDetails(error = error),
            BlockTiming(
                startedAt = turnBlockStartedAt(ids.blockId) ?: endedAt,
                endedAt = endedAt,
                firstChunkAt = turnBlockFirstChunkAt(ids.blockId),
            ),
        ),
        sessionId,
    )
}

/**
 * Marks every still-pending or running block of one assistant message as error in one conditional
 * update. Content, block order, previous timing and every other column stay as committed; only
 * status, error and ended_at move. Returns the number of settled rows.
 */
internal fun SqlOperations.settleRunningTurnBlocks(assistantId: String, sessionId: String, at: Instant, error: String): Int {
    val running = query(
        """SELECT b.id FROM chat_v2_blocks b
        JOIN chat_v2_messages m ON m.id=b.message_id
        WHERE m.id=? AND m.session_id=? AND b.status IN ('pending','running')
        """.trimIndent(),
        listOf(text(assistantId), text(sessionId)),
    ) { it.text(0) }
    if (running.isEmpty()) return 0
    execute(
        """UPDATE chat_v2_blocks SET status='error',error=?,ended_at=?
        WHERE message_id=? AND status IN ('pending','running')
        """.trimIndent(),
        listOf(text(error), SqlValue.Integer(at.toEpochMilli()), text(assistantId)),
    )
    return running.size
}
