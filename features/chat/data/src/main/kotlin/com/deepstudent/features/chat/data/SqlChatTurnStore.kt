package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.BlockTiming
import com.deepstudent.features.chat.api.ChatAttachmentRecord
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatBudgetPolicy
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnIds
import com.deepstudent.features.chat.api.ChatTurnInFlight
import com.deepstudent.features.chat.api.ChatTurnRecoveryPort
import com.deepstudent.features.chat.api.ChatTurnRequest
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnWritePort
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.BusinessCompletion
import com.deepstudent.services.runtime.api.BusinessCompletionSource
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

/** The single chat_v2 owner for one turn, including the Android-private terminal outbox. */
class SqlChatTurnStore(
    private val database: () -> SqlDatabase,
    private val clock: () -> Instant = { Instant.now() },
    private val logger: Logger = NoopLogger,
    budgetPolicy: ChatBudgetPolicy? = null,
) : ChatTurnWritePort,
    ChatTurnRecoveryPort,
    BusinessCompletionSource {
    constructor(database: SqlDatabase, logger: Logger = NoopLogger) : this({ database }, { Instant.now() }, logger)

    private val budget = budgetPolicy?.let(::SqlChatBudget)

    init {
        val db = database()
        db.ensureChatTurnSchema()
        budget?.initialize(db)
    }

    override suspend fun begin(request: ChatTurnRequest, startedAt: Instant) = operation("begin") { context ->
        database().transaction {
            context.ensureActive()
            request.budget?.let { checkNotNull(budget).reserve(this, it, request.budgetAttempt(), startedAt) }
            val ids = ChatTurnIds.of(request.taskId, request.generation)
            val at = startedAt.toEpochMilli()
            putSession(
                ChatSession(
                    id = request.sessionId,
                    mode = "general_chat",
                    createdAt = databaseTimestamp(startedAt),
                    updatedAt = databaseTimestamp(startedAt),
                ),
            )
            putMessage(ChatMessage(ids.userId, request.sessionId, "user", listOf(userBlockId(request)), at))
            putBlock(
                ChatBlock(
                    userBlockId(request),
                    ids.userId,
                    "content",
                    "success",
                    0,
                    BlockDetails(content = request.prompt),
                ),
                request.sessionId,
            )
            putMessage(ChatMessage(ids.assistantId, request.sessionId, "assistant", listOf(ids.blockId), at))
            putBlock(
                ChatBlock(
                    ids.blockId,
                    ids.assistantId,
                    "content",
                    "running",
                    0,
                    timing = BlockTiming(startedAt = at),
                ),
                request.sessionId,
            )
            context.ensureActive()
        }
    }

    override suspend fun attachPrepared(request: ChatTurnRequest, records: List<ChatAttachmentRecord>) =
        operation("attach_prepared") { context ->
            database().transaction {
                context.ensureActive()
                check(readChatTurnFact(this, request.taskId, request.generation) == null) { "chat turn already settled" }
                val message = ChatTurnIds.of(request.taskId, request.generation).userId
                putPreparedChatAttachments(message, records, databaseTimestamp(clock()))
                context.ensureActive()
            }
        }

    override suspend fun append(request: ChatTurnRequest, blocks: List<ChatTurnBlock>, firstChunkAt: Instant?, updatedAt: Instant) =
        operation("append") { context ->
            database().transaction {
                context.ensureActive()
                // A terminal fact is authoritative: a late append never rewrites settled rows.
                if (readChatTurnFact(this, request.taskId, request.generation) == null) {
                    appendBlocks(request, blocks, firstChunkAt, updatedAt)
                }
                context.ensureActive()
            }
        }

    /**
     * Contract: [blocks] is in first-appearance order and only its final block may have changed,
     * so only that row and the message id list are touched.
     */
    private fun SqlOperations.appendBlocks(
        request: ChatTurnRequest,
        blocks: List<ChatTurnBlock>,
        firstChunkAt: Instant?,
        updatedAt: Instant,
    ) {
        if (blocks.isEmpty()) return
        val ids = ChatTurnIds.of(request.taskId, request.generation)
        val index = blocks.lastIndex
        val at = updatedAt.toEpochMilli()
        putRunningTurnBlock(ids, request.sessionId, blocks[index], index, firstChunkAt?.toEpochMilli(), at)
        putMessage(
            ChatMessage(ids.assistantId, request.sessionId, "assistant", turnBlockIds(ids, blocks), messageTimestamp(ids.assistantId, at)),
        )
    }

    override suspend fun complete(request: ChatTurnRequest, blocks: List<ChatTurnBlock>, usage: ChatTurnUsage?, endedAt: Instant) =
        finish(request, blocks, usage, endedAt, "success")
    override suspend fun fail(request: ChatTurnRequest, blocks: List<ChatTurnBlock>, usage: ChatTurnUsage?, endedAt: Instant) =
        finish(request, blocks, usage, endedAt, "error")
    override suspend fun cancel(request: ChatTurnRequest, blocks: List<ChatTurnBlock>, usage: ChatTurnUsage?, endedAt: Instant) =
        finish(request, blocks, usage, endedAt, "cancelled")

    override suspend fun interrupt(request: ChatTurnRequest, endedAt: Instant) {
        settleInterrupted(request.taskId, request.generation, request.sessionId, endedAt)
    }

    override suspend fun loadInFlight(taskId: TaskId, sessionId: String): ChatTurnInFlight? =
        loadInFlight(taskId, generation = 1L, sessionId = sessionId)

    override suspend fun loadInFlight(taskId: TaskId, generation: Long, sessionId: String): ChatTurnInFlight? =
        operation("load_in_flight") { context ->
            database().readSnapshot { readInFlight(database(), taskId, generation, sessionId) }
        }

    /**
     * Settles every still-running block of this generation's assistant message. A terminal fact is
     * authoritative when present; blocks alone are not a business fact. Returns null when nothing
     * durable was left running, so a repeated interrupt is a no-op.
     */
    override suspend fun settleInterrupted(taskId: TaskId, generation: Long, sessionId: String, at: Instant): RuntimeState? =
        operation("settle_interrupted") { context ->
            database().transaction {
                context.ensureActive()
                readChatTurnFact(this, taskId, generation)?.let { return@transaction it.completion.state }
                budget?.settle(this, ChatBudgetAttempt(taskId, generation), null, at)
                val settled = settleRunningTurnBlocks(ChatTurnIds.of(taskId, generation).assistantId, sessionId, at, INTERRUPTED_ERROR)
                if (settled == 0) return@transaction null
                context.ensureActive()
                RuntimeState.INTERRUPTED
            }
        }

    override suspend fun find(taskId: TaskId, generation: Long): BusinessCompletion? = operation("find") { context ->
        val db = database()
        db.readSnapshot { readChatTurnFact(this, taskId, generation)?.completion }
    }

    override suspend fun pending(consumerId: String, limit: Int): List<BusinessCompletion> = operation("pending") { context ->
        val db = database()
        db.readSnapshot { readChatTurnPendingFacts(this, consumerId, limit).map(ChatTurnFact::completion) }
    }

    override suspend fun acknowledge(consumerId: String, factId: String) = operation("ack") { context ->
        database().transaction {
            context.ensureActive()
            acknowledgeFact(consumerId, factId, clock())
            context.ensureActive()
        }
    }

    private suspend fun finish(
        request: ChatTurnRequest,
        blocks: List<ChatTurnBlock>,
        usage: ChatTurnUsage?,
        endedAt: Instant,
        businessStatus: String,
    ) = operation("finish_$businessStatus") { context ->
        database().transaction {
            context.ensureActive()
            if (existingFactConflicts(request, businessStatus)) return@transaction
            putTerminalSessionAndUserRows(request, endedAt)
            if (businessStatus == "success") {
                // The final projection is authoritative and already durable in its rows.
                putTerminalBlocks(request, blocks, endedAt)
            } else {
                // Failure and cancellation settle the rows the backend already committed: a
                // caller projection that lags the stream must never overwrite newer text.
                val ids = ChatTurnIds.of(request.taskId, request.generation)
                settleRunningTurnBlocks(ids.assistantId, request.sessionId, endedAt, errorFor(businessStatus))
            }
            putTerminalFact(request, usage, endedAt, businessStatus)
            context.ensureActive()
        }
    }

    private fun SqlOperations.existingFactConflicts(request: ChatTurnRequest, businessStatus: String): Boolean {
        val existing = readChatTurnFact(this, request.taskId, request.generation) ?: return false
        if (existing.status != businessStatus) conflict()
        return true
    }

    private fun SqlOperations.putTerminalSessionAndUserRows(request: ChatTurnRequest, endedAt: Instant) {
        val ids = ChatTurnIds.of(request.taskId, request.generation)
        val at = endedAt.toEpochMilli()
        val startedAt = sessionCreatedAt(request.sessionId) ?: endedAt
        putSession(ChatSession(request.sessionId, "general_chat", databaseTimestamp(startedAt), databaseTimestamp(endedAt)))
        putMessage(ChatMessage(ids.userId, request.sessionId, "user", listOf(userBlockId(request)), messageTimestamp(ids.userId, at)))
        putBlock(
            ChatBlock(
                userBlockId(request),
                ids.userId,
                "content",
                "success",
                0,
                BlockDetails(content = request.prompt),
            ),
            request.sessionId,
        )
    }

    private fun SqlOperations.putTerminalBlocks(request: ChatTurnRequest, blocks: List<ChatTurnBlock>, endedAt: Instant) {
        val ids = ChatTurnIds.of(request.taskId, request.generation)
        val at = endedAt.toEpochMilli()
        putMessage(
            ChatMessage(ids.assistantId, request.sessionId, "assistant", turnBlockIds(ids, blocks), messageTimestamp(ids.assistantId, at)),
        )
        if (blocks.isEmpty()) {
            settleEmptyTurnAnchor(ids, request.sessionId, "success", null, at)
            return
        }
        blocks.forEachIndexed { index, block ->
            putTerminalTurnBlock(ids, request.sessionId, block, index, "success", null, at)
        }
    }

    private fun SqlOperations.putTerminalFact(request: ChatTurnRequest, usage: ChatTurnUsage?, endedAt: Instant, businessStatus: String) {
        val terminal = ChatTurnFact(
            factId(request),
            request.taskId,
            request.generation,
            businessStatus,
            request.sessionId,
            receipt(request),
            endedAt,
        )
        val cost = request.budget?.let { checkNotNull(budget).settle(this, request.budgetAttempt(), usage, endedAt) }
        putFact(terminal)
        putUsageCandidate(terminal, usage, cost)
    }

    private fun SqlOperations.sessionCreatedAt(sessionId: String): Instant? =
        query("SELECT created_at FROM chat_v2_sessions WHERE id=?", listOf(text(sessionId))) {
            Instant.parse(it.text(0).replace("+00:00", "Z"))
        }.singleOrNull()

    private fun SqlOperations.messageTimestamp(messageId: String, fallback: Long): Long =
        query("SELECT timestamp FROM chat_v2_messages WHERE id=?", listOf(text(messageId))) {
            it.long(0)
        }.singleOrNull() ?: fallback

    /**
     * Text comes only from this generation's ordered content blocks, so thinking never pollutes
     * the replay text; the whole turn state is the anchor row's status.
     */
    private fun readInFlight(db: SqlDatabase, taskId: TaskId, generation: Long, sessionId: String): ChatTurnInFlight? {
        val ids = ChatTurnIds.of(taskId, generation)
        val rows = readTurnBlockRows(db, ids.assistantId, sessionId)
        if (rows.isEmpty()) return null
        val anchor = rows.first()
        val text = rows.filter { it.type == "content" }.joinToString(separator = "") { it.content ?: "" }
        return ChatTurnInFlight(text, anchor.status, anchor.error)
    }

    private suspend fun <T> operation(stage: String, body: suspend (kotlin.coroutines.CoroutineContext) -> T): T =
        withContext(Dispatchers.IO) {
            val started = System.nanoTime()
            try {
                val active = currentCoroutineContext()
                active.ensureActive()
                val result = body(active)
                trace(stage, "completed", started)
                result
            } catch (failure: CancellationException) {
                trace(stage, "cancelled", started)
                throw failure
            } catch (failure: Exception) {
                trace(stage, "failed", started)
                throw failure
            }
        }

    private fun trace(stage: String, outcome: String, started: Long) {
        val record = LogRecord(
            level = if (outcome == "failed") LogLevel.WARN else LogLevel.INFO,
            event = "chat.turn.$stage",
            fields = com.deepstudent.core.common.json.JsonValue.Object.Builder()
                .put("owner", "features/chat/data").put("database", "chat_v2").put("stage", stage)
                .put("outcome", outcome).put("duration", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
                .build(),
        )
        try {
            logger.log(record)
        } catch (_: Exception) { }
    }

    private companion object {
        const val INTERRUPTED_ERROR = "chat turn interrupted"
        const val FAILED_ERROR = "chat turn failed"
        const val CANCELLED_ERROR = "chat turn cancelled"
        fun conflict(): Nothing = throw IllegalStateException("conflicting chat turn terminal fact")
        fun errorFor(status: String): String = if (status == "cancelled") CANCELLED_ERROR else FAILED_ERROR
    }
}

private fun userBlockId(request: ChatTurnRequest): String =
    "blk_${UUID.nameUUIDFromBytes("${request.taskId.value}:${request.generation}:user:block".encodeToByteArray())}"
private fun factId(request: ChatTurnRequest): String =
    "chat_turn:${UUID.nameUUIDFromBytes("${request.taskId.value}:${request.generation}:fact".encodeToByteArray())}"
private fun receipt(request: ChatTurnRequest): String =
    UUID.nameUUIDFromBytes("${request.taskId.value}:${request.generation}:receipt".encodeToByteArray()).toString()
internal fun databaseTimestamp(time: Instant): String = time.toString().removeSuffix("Z") + "+00:00"

private fun ChatTurnRequest.budgetAttempt() = ChatBudgetAttempt(taskId, generation)

internal fun SqlOperations.putUsageCandidate(fact: ChatTurnFact, usage: ChatTurnUsage?, cost: Double? = null) {
    if (usage == null) return
    execute(
        """INSERT OR IGNORE INTO __android_chat_turn_usage(
        fact_id,task_id,generation,session_id,variant_id,provider,model,api_config_id,adapter,
        prompt_tokens,completion_tokens,total_tokens,reasoning_tokens,cached_tokens,cache_write_tokens,
        token_source,status,error_message,created_at,cost_estimate) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """.trimIndent(),
        listOf(
            text(fact.factId), text(fact.taskId.value), SqlValue.Integer(fact.generation),
            text(fact.sessionId), text(ChatTurnIds.of(fact.taskId, fact.generation).assistantId),
            text(usage.metadata.provider), text(usage.metadata.model), text(usage.metadata.configId),
            text(usage.metadata.adapter), usage.promptTokens.toSql(), usage.completionTokens.toSql(),
            reportedTotal(usage).toSql(), usage.reasoningTokens.toSql(), usage.cachedTokens.toSql(),
            usage.cacheWriteTokens.toSql(), text(usage.accounting.source.wireValue), text(fact.status),
            text(usageError(fact.status)), text(fact.committedAt.toString()), cost?.let(SqlValue::Real) ?: SqlValue.Null,
        ),
    )
}

internal fun readChatTurnUsageCandidate(
    scope: com.deepstudent.platform.database.SqlReadOperations,
    taskId: TaskId,
    generation: Long,
): ChatTurnUsageRow? = scope.query(
    """SELECT fact_id,task_id,generation,provider,model,api_config_id,adapter,prompt_tokens,completion_tokens,total_tokens,
        reasoning_tokens,cached_tokens,cache_write_tokens,status,error_message,created_at,session_id,variant_id,token_source,cost_estimate
        FROM __android_chat_turn_usage WHERE task_id=? AND generation=?
    """.trimIndent(),
    listOf(text(taskId.value), SqlValue.Integer(generation)),
) { row ->
    ChatTurnUsageRow(
        identity = ChatTurnUsageIdentity(row.text(0), TaskId.parse(row.text(1)), row.long(2), row.text(16), row.text(17)),
        provider = ChatTurnUsageProvider(row.text(3), row.text(4), row.text(5), row.text(6)),
        counts = ChatTurnUsageCounts(row.optLong(7), row.optLong(8), row.optLong(9), row.optLong(10), row.optLong(11), row.optLong(12)),
        outcome = ChatTurnUsageOutcome(row.text(13), row.optText(14), row.text(15), row.text(18), row.optDouble(19)),
    )
}.singleOrNull()

data class ChatTurnUsageRow(
    val identity: ChatTurnUsageIdentity,
    val provider: ChatTurnUsageProvider,
    val counts: ChatTurnUsageCounts,
    val outcome: ChatTurnUsageOutcome,
)

data class ChatTurnUsageIdentity(val factId: String, val taskId: TaskId, val generation: Long, val sessionId: String, val variantId: String)
data class ChatTurnUsageProvider(val provider: String, val model: String, val configId: String, val adapter: String)
data class ChatTurnUsageCounts(
    val promptTokens: Long?,
    val completionTokens: Long?,
    val totalTokens: Long?,
    val reasoningTokens: Long?,
    val cachedTokens: Long?,
    val cacheWriteTokens: Long?,
)
data class ChatTurnUsageOutcome(
    val status: String,
    val errorMessage: String?,
    val createdAt: String,
    val tokenSource: String,
    val estimatedCostUsd: Double?,
)

private fun com.deepstudent.platform.database.SqlRow.optDouble(index: Int): Double? = if (isNull(index)) null else double(index)
private fun com.deepstudent.platform.database.SqlRow.optLong(index: Int): Long? = if (isNull(index)) null else long(index)
private fun com.deepstudent.platform.database.SqlRow.optText(index: Int): String? = if (isNull(index)) null else text(index)
private fun Long?.toSql() = this?.let(SqlValue::Integer) ?: SqlValue.Null
private fun usageError(status: String): String? = when (status) {
    "error" -> "chat turn failed"
    "cancelled" -> "chat turn cancelled"
    else -> null
}

private fun reportedTotal(usage: ChatTurnUsage): Long? {
    usage.totalTokens?.let { return it }
    val input = usage.promptTokens ?: return null
    val output = usage.completionTokens ?: return null
    return if (input <= Long.MAX_VALUE - output) input + output else null
}
