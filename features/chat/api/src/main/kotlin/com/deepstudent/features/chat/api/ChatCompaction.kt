package com.deepstudent.features.chat.api

data class MemoryFlushSegment(val segmentId: String, val ordinal: Int, val text: String)

class ChatCompactionCommit(
    val sessionId: String,
    val range: ChatCompactionRange,
    val summary: ChatCompactionSummary,
    val createdAtMillis: Long,
    val memoryFlushSegments: List<MemoryFlushSegment>,
) {
    init {
        require(sessionId.isNotBlank() && createdAtMillis >= 0)
        require(memoryFlushSegments.map(MemoryFlushSegment::ordinal) == memoryFlushSegments.indices.toList())
        require(memoryFlushSegments.map(MemoryFlushSegment::segmentId).distinct().size == memoryFlushSegments.size)
    }
}

class ChatCompactionRange(
    val expectedActiveCompactionId: String?,
    val expectedMessageIds: List<String>,
    val startMessageId: String,
    val endExclusiveMessageId: String,
) {
    init {
        require(startMessageId in expectedMessageIds && endExclusiveMessageId in expectedMessageIds)
    }
}

class ChatCompactionSummary(
    val text: String,
    val reason: String,
    val automatic: Boolean,
    val degraded: Boolean,
    val modelId: String,
    val modelConfigId: String,
) {
    init {
        require(text.isNotBlank())
        require(reason == "auto" || reason == "manual" || reason == "overflow")
    }
}

/** The before revision and exact frozen history produced by the same compaction transaction. */
class ChatCompactionReceipt(val beforeRevision: String, val history: ChatContextHistory)

data class PendingMemoryFlush(
    val segmentId: String,
    val compactionId: String,
    val sessionId: String,
    val ordinal: Int,
    val text: String,
    val extractionJson: String?,
    val factsCompleted: Int,
    val activitiesCompleted: Int,
)

/** Lease-protected, ordered worker ledger. Text payloads are cleared only after successful completion. */
interface ChatMemoryFlushLedger {
    suspend fun claimNext(sessionId: String?, workerId: String, nowMillis: Long): PendingMemoryFlush?
    suspend fun saveExtraction(segmentId: String, workerId: String, json: String, nowMillis: Long): Boolean
    suspend fun updateProgress(segmentId: String, workerId: String, facts: Int, activities: Int, nowMillis: Long): Boolean
    suspend fun complete(segmentId: String, workerId: String, nowMillis: Long): Boolean
    suspend fun release(segmentId: String, workerId: String, errorCode: String, nowMillis: Long): Boolean
    suspend fun skipPending(sessionId: String?, reason: String, nowMillis: Long): Int
}
