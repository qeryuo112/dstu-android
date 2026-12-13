package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.api.ActiveChatCompaction
import com.deepstudent.features.chat.api.ChatBranchResult
import com.deepstudent.features.chat.api.ChatConversationOperations
import com.deepstudent.features.chat.api.ChatHistoryView
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.ChatVariantDeletion
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.features.chat.api.chatInvalidOperation
import com.deepstudent.features.chat.backend.application.ChatBranchCopy
import com.deepstudent.features.chat.backend.application.ChatBranchPlan
import com.deepstudent.features.chat.backend.application.ChatSessionSkillProjection
import com.deepstudent.features.chat.backend.application.ChatVariantChanges
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

class SqlChatConversationMutations(
    private val database: () -> SqlDatabase,
    private val logger: Logger = NoopLogger,
    private val clock: () -> Instant = Instant::now,
    private val branchAssetCopies: ChatBranchAssetCopies? = null,
) : ChatConversationOperations {
    override suspend fun snapshot(sessionId: String): ChatHistoryView? = withContext(Dispatchers.IO) {
        database().readSnapshot {
            val chat = readChat(sessionId) ?: return@readSnapshot null
            ChatHistoryView(TurnSnapshot.freeze(chat).conversation, chatHistoryRevision(sessionId))
        }
    }

    override suspend fun branch(target: ChatMessageTarget): ChatBranchResult = withContext(Dispatchers.IO) {
        val active = currentCoroutineContext()
        val correlation = CorrelationId.parse(UUID.randomUUID().toString())
        val started = System.nanoTime()
        val prepared = mutableListOf<ChatBranchAssetCopy>()
        try {
            val snapshot = database().readSnapshot {
                requireCurrent(target)
                val chat = loadWritableChat(target.sessionId)
                chat.messages.requireOwnedMessage(target)
                requireIdleChatGeneration(target.sessionId)
                val at = clock()
                val compaction = activeChatCompaction(chat.session)
                val summary = compaction?.additionalSummary(chat, target.messageId)
                val plan = ChatBranchCopy.plan(chat, target.messageId, at, compaction?.id, summary)
                val messageIds = plan.ids.messages.keys
                BranchSnapshot(at, plan, compaction, branchAttachmentIds(messageIds), branchAttachmentRows(messageIds))
            }
            val paths = prepareBranchAssets(snapshot, prepared, active::ensureActive)
            val result = database().transaction {
                active.ensureActive()
                requireCurrent(target)
                val chat = loadWritableChat(target.sessionId)
                chat.messages.requireOwnedMessage(target)
                requireIdleChatGeneration(target.sessionId)
                val plan = snapshot.plan
                val id = plan.conversation.session.id
                val attachmentIds = writeBranch(plan, snapshot.attachmentIds, paths)
                snapshot.compaction?.let { copyBranchCompaction(it, plan.conversation, plan.ids.messages, snapshot.at) }
                copyBranchSessionState(target.sessionId, id, databaseTimestamp(snapshot.at))
                ChatBranchResult(id, plan.ids.copy(attachments = attachmentIds)).also { active.ensureActive() }
            }
            trace("branch", "completed", started, correlation)
            result
        } catch (cancelled: CancellationException) {
            cleanupBranchAssets(prepared, cancelled)
            trace("branch", "cancelled", started, correlation)
            throw cancelled
        } catch (failure: Exception) {
            cleanupBranchAssets(prepared, failure)
            trace("branch", "rejected", started, correlation)
            throw failure
        }
    }

    override suspend fun selectVariant(target: ChatMessageTarget, variantId: String) = mutate("select", target) { now ->
        val message = loadWritableChat(target.sessionId).messages.requireOwnedMessage(target)
        val updated = ChatVariantChanges.select(message, variantId)
        if (message.links.activeVariantId != variantId) {
            putMessage(updated)
            applySelectedSkills(updated, now)
        }
    }

    override suspend fun deleteVariant(target: ChatMessageTarget, variantId: String): ChatVariantDeletion =
        mutate("delete", target) { now ->
            val chat = loadWritableChat(target.sessionId)
            val message = chat.messages.requireOwnedMessage(target)
            requireIdleChatGeneration(target.sessionId)
            val removal = ChatVariantChanges.delete(message, chat.blocks.filter { it.messageId == message.id }, variantId)
            val changed = removal.message
            deleteVariantBlocks(message.id, removal.blockIds)
            putMessage(changed)
            if (changed.links.activeVariantId != message.links.activeVariantId) applySelectedSkills(changed, now)
            ChatVariantDeletion(variantId, removal.remainingCount, changed.links.activeVariantId)
        }

    private suspend fun <T> mutate(stage: String, target: ChatMessageTarget, write: SqlOperations.(Instant) -> T): T =
        withContext(Dispatchers.IO) {
            val active = currentCoroutineContext()
            val correlation = CorrelationId.parse(UUID.randomUUID().toString())
            val started = System.nanoTime()
            try {
                val result = database().transaction {
                    active.ensureActive()
                    requireCurrent(target)
                    write(clock()).also { active.ensureActive() }
                }
                trace(stage, "completed", started, correlation)
                result
            } catch (cancelled: CancellationException) {
                trace(stage, "cancelled", started, correlation)
                throw cancelled
            } catch (failure: Exception) {
                trace(stage, "rejected", started, correlation)
                throw failure
            }
        }

    private suspend fun prepareBranchAssets(
        snapshot: BranchSnapshot,
        prepared: MutableList<ChatBranchAssetCopy>,
        checkpoint: () -> Unit,
    ): Map<String, String> {
        val paths = linkedMapOf<String, String>()
        for (row in snapshot.attachmentRows) {
            checkpoint()
            val copy = branchAssetCopy(row, snapshot) ?: continue
            val copies = branchAssetCopies ?: chatInvalidOperation(
                "CHAT_ATTACHMENT_ASSET_UNAVAILABLE",
                "chat attachment asset copy unavailable",
            )
            if (copies.copy(copy)) prepared += copy
            paths[row.id] = copy.targetPath
        }
        return paths
    }

    private fun branchAssetCopy(row: ChatBranchAttachmentRow, snapshot: BranchSnapshot): ChatBranchAssetCopy? {
        if (row.status != "ready" || row.deletedAt != null) return null
        val source = canonicalBranchSource(row) ?: return null
        val newId = snapshot.attachmentIds.getValue(row.messageId).getValue(row.id)
        return ChatBranchAssetCopy(source.path, "$ATTACHMENT_PATH_PREFIX$newId/${source.sha256}", row.size, source.sha256)
    }

    private fun canonicalBranchSource(row: ChatBranchAttachmentRow): BranchAssetSource? {
        val path = row.storagePath
        if (path == null) {
            if (row.contentHash != null) invalidBranchAsset()
            return null
        }
        val match = CANONICAL_ATTACHMENT_PATH.matchEntire(path)
        if (match == null) {
            if (path.startsWith(ATTACHMENT_PATH_PREFIX) || row.contentHash != null) invalidBranchAsset()
            return null
        }
        val hash = match.groupValues[2]
        if (match.groupValues[1] != row.id || hash != row.contentHash || row.size < 0) invalidBranchAsset()
        return BranchAssetSource(path, hash)
    }

    private suspend fun cleanupBranchAssets(prepared: List<ChatBranchAssetCopy>, failure: Throwable) {
        val copies = branchAssetCopies ?: return
        withContext(NonCancellable) {
            prepared.asReversed().forEach { copy ->
                runCatching { copies.remove(copy) }.onFailure(failure::addSuppressed)
            }
        }
    }

    private fun trace(stage: String, outcome: String, started: Long, correlation: CorrelationId) {
        val fields = JsonValue.Object.Builder().put("owner", "chat/conversation").put("stage", stage).put("outcome", outcome)
            .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L).build()
        runCatching { logger.log(LogRecord(LogLevel.INFO, "chat.conversation.$stage", correlationId = correlation, fields = fields)) }
    }
}

private data class BranchSnapshot(
    val at: Instant,
    val plan: ChatBranchPlan,
    val compaction: ActiveChatCompaction?,
    val attachmentIds: Map<String, Map<String, String>>,
    val attachmentRows: List<ChatBranchAttachmentRow>,
)

private data class BranchAssetSource(val path: String, val sha256: String)

private const val ATTACHMENT_PATH_PREFIX = "active/chat_attachments/"
private val CANONICAL_ATTACHMENT_PATH = Regex("active/chat_attachments/([A-Za-z0-9_-]{1,128})/([a-f0-9]{64})")

private fun invalidBranchAsset(): Nothing = chatInvalidOperation("CHAT_ATTACHMENT_REFERENCE_CHANGED", "chat attachment reference changed")

internal fun com.deepstudent.platform.database.SqlReadOperations.loadWritableChat(sessionId: String) =
    (readChat(sessionId) ?: chatInvalidOperation("CHAT_SESSION_NOT_FOUND", "chat session not found")).also { it.session.requireWritable() }

internal fun SqlOperations.deleteVariantBlocks(messageId: String, blockIds: Set<String>) {
    blockIds.forEach { id ->
        execute("DELETE FROM chat_v2_blocks WHERE id=? AND message_id=?", listOf(text(id), text(messageId)))
    }
}

internal fun SqlOperations.applySelectedSkills(message: ChatMessage, at: Instant) {
    val active = message.links.activeVariantId ?: return
    val chosen = message.variantItems()?.firstOrNull { it.id == active } ?: return
    ChatSessionSkillProjection.activate(chosen)?.let { writeSelectedSkills(message.sessionId, it, at.toString()) }
}
