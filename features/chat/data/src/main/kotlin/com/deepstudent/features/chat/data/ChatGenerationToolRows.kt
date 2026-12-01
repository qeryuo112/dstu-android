package com.deepstudent.features.chat.data

import com.deepstudent.features.chat.backend.application.ChatGenerationToolBlock
import com.deepstudent.platform.database.SqlOperations
import java.time.Instant

internal fun SqlOperations.persistGenerationToolBatch(
    run: StoredChatGeneration,
    slotId: String,
    blocks: List<ChatGenerationToolBlock>,
    at: Instant,
) {
    require(blocks.isNotEmpty()) { "empty tool batch" }
    val owner = run.blockVariantId(slotId)
    val message = generationAssistant(run)
    requireVariantBlockCapacity(run, slotId, blocks.size)
    val firstIndex = nextGenerationBlockIndex(run)
    val timestamp = at.toEpochMilli()
    for ((index, block) in blocks.withIndex()) {
        execute(
            """INSERT INTO chat_v2_blocks(id,message_id,block_type,status,block_index,tool_name,tool_call_id,
               tool_input_json,tool_output_json,error,variant_id,started_at,ended_at,first_chunk_at)
               VALUES(?,?,'mcp_tool',?,?,?,?,?,?,?,?,?,?,?)""",
            listOf(
                text(block.id), text(run.assistantId), text(if (block.error == null) "success" else "error"),
                integer(Math.addExact(firstIndex, index.toLong())), text(block.name), text(block.callId),
                json(block.input), json(block.output), text(block.error), text(owner),
                integer(timestamp), integer(timestamp), integer(timestamp),
            ),
        )
    }
    appendGenerationBlockReferences(message, owner, blocks.map { it.id })
}
