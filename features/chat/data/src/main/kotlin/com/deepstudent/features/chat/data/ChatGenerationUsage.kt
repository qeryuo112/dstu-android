package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.backend.application.ChatVariantOutcome
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import java.time.Instant

internal fun SqlOperations.createVariantUsageOutbox() {
    execute(
        """CREATE TABLE IF NOT EXISTS __android_chat_variant_usage(
        task_id TEXT NOT NULL,generation INTEGER NOT NULL,variant_id TEXT NOT NULL,session_id TEXT NOT NULL,
        provider TEXT NOT NULL,model TEXT NOT NULL,api_config_id TEXT NOT NULL,adapter TEXT NOT NULL,
        prompt_tokens INTEGER,completion_tokens INTEGER,total_tokens INTEGER,reasoning_tokens INTEGER,
        cached_tokens INTEGER,cache_write_tokens INTEGER,token_source TEXT NOT NULL,state TEXT NOT NULL,
        created_at TEXT NOT NULL,cost_estimate REAL,acknowledged INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(task_id,generation,variant_id))
        """.trimIndent(),
    )
}

internal fun SqlOperations.putVariantUsage(run: StoredChatGeneration, id: String, outcome: ChatVariantOutcome, cost: Double?, at: Instant) {
    val usage = outcome.usage ?: return
    val metadata = usage.metadata
    execute(
        """INSERT INTO __android_chat_variant_usage(task_id,generation,variant_id,session_id,provider,model,api_config_id,adapter,
        prompt_tokens,completion_tokens,total_tokens,reasoning_tokens,cached_tokens,cache_write_tokens,token_source,state,created_at,cost_estimate)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(task_id,generation,variant_id) DO NOTHING
        """.trimIndent(),
        run.args() + listOf(
            text(id), text(run.sessionId), text(metadata.provider), text(metadata.model), text(metadata.configId),
            text(metadata.adapter), integer(usage.promptTokens), integer(usage.completionTokens), integer(usage.totalTokens),
            integer(
                usage.reasoningTokens,
            ),
            integer(usage.cachedTokens), integer(usage.cacheWriteTokens), text(usage.accounting.source.wireValue),
            text(outcome.phase.wire), text(at.toString()), cost?.let(SqlValue::Real) ?: SqlValue.Null,
        ),
    )
}

internal fun SqlReadOperations.pendingVariantUsage(taskId: TaskId?, generation: Long?, limit: Int): List<ChatTurnUsageRow> {
    val exists = query("SELECT 1 FROM sqlite_master WHERE name='__android_chat_variant_usage' AND type='table'") { it.long(0) }.isNotEmpty()
    if (!exists) return emptyList()
    val filter = if (taskId == null) "" else " AND task_id=? AND generation=?"
    val args = if (taskId == null) emptyList() else listOf(text(taskId.value), integer(requireNotNull(generation)))
    return query(
        "$PENDING_VARIANTS$filter ORDER BY task_id,generation,variant_id LIMIT ?",
        args + integer(limit.toLong()),
        ::variantUsageRow,
    )
}

internal fun SqlOperations.acknowledgeVariantUsage(row: ChatTurnUsageIdentity) = execute(
    "UPDATE __android_chat_variant_usage SET acknowledged=1 WHERE task_id=? AND generation=? AND variant_id=?",
    listOf(text(row.taskId.value), integer(row.generation), text(row.variantId)),
)

private fun variantUsageRow(row: SqlRow): ChatTurnUsageRow {
    val task = TaskId.parse(row.text(0))
    val generation = row.long(1)
    val variant = row.text(2)
    val identity = ChatTurnUsageIdentity("", task, generation, row.text(3), variant)
    val state = row.text(15)
    val outcome = ChatTurnUsageOutcome(
        state,
        "chat variant $state".takeUnless { state == "success" },
        row.text(16),
        row.text(14),
        if (row.isNull(17)) null else row.double(17),
    )
    return ChatTurnUsageRow(
        identity,
        ChatTurnUsageProvider(row.text(4), row.text(5), row.text(6), row.text(7)),
        ChatTurnUsageCounts(row.optInt(8), row.optInt(9), row.optInt(10), row.optInt(11), row.optInt(12), row.optInt(13)),
        outcome,
    )
}

private fun SqlRow.optInt(index: Int) = if (isNull(index)) null else long(index)

private const val PENDING_VARIANTS = """SELECT task_id,generation,variant_id,session_id,provider,model,api_config_id,adapter,
    prompt_tokens,completion_tokens,total_tokens,reasoning_tokens,cached_tokens,cache_write_tokens,token_source,state,created_at,cost_estimate
    FROM __android_chat_variant_usage WHERE acknowledged=0 AND prompt_tokens IS NOT NULL AND completion_tokens IS NOT NULL AND total_tokens IS NOT NULL"""
