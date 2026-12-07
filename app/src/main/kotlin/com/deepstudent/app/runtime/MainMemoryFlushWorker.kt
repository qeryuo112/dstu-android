package com.deepstudent.app.runtime

import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.api.ChatMemoryFlushLedger
import com.deepstudent.features.chat.api.PendingMemoryFlush
import com.deepstudent.features.chat.backend.context.InjectedContext
import com.deepstudent.features.notes.api.MemoryNotes
import com.deepstudent.features.notes.api.WriteMemory
import com.deepstudent.services.providers.api.ProviderCallAccess
import com.deepstudent.services.providers.api.ProviderCancellation
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderMessage
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.api.ProviderRole
import com.deepstudent.services.providers.api.ProviderSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import java.util.UUID

/** Ordered lease worker for frozen pre-compaction transcript segments. */
internal class MainMemoryFlushWorker(
    private val ledger: ChatMemoryFlushLedger,
    private val memory: MemoryNotes,
    private val config: ProviderConfigService,
    private val access: ProviderCallAccess,
    private val logger: Logger = AndroidOperationLogger,
) {
    suspend fun drain(sessionId: String?, selection: ProviderSelection): Int {
        val correlation = CorrelationId.parse(UUID.randomUUID().toString())
        val startNanos = System.nanoTime()
        if (memory.isMemoryPrivacyMode()) {
            ledger.skipPending(sessionId, "MEMORY_PRIVACY_ENABLED", System.currentTimeMillis())
            log(correlation, "skipped_privacy", startNanos)
            return 0
        }
        if (!memory.isMemoryAutoExtractEnabled()) {
            ledger.skipPending(sessionId, "MEMORY_AUTO_EXTRACT_DISABLED", System.currentTimeMillis())
            log(correlation, "skipped_disabled", startNanos)
            return 0
        }
        val workerId = "memory_${UUID.randomUUID()}"
        var processed = 0
        for (index in 0 until MAX_BATCH) {
            val pending = ledger.claimNext(sessionId, workerId, System.currentTimeMillis()) ?: break
            try {
                process(pending, workerId, selection)
                processed++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ledger.release(pending.segmentId, workerId, "MEMORY_FLUSH_FAILED", System.currentTimeMillis())
                log(correlation, "retry_pending", startNanos)
                return processed
            }
        }
        log(correlation, if (processed == 0) "empty" else "completed", startNanos)
        return processed
    }

    private suspend fun process(pending: PendingMemoryFlush, workerId: String, selection: ProviderSelection) {
        val extraction = loadExtraction(pending, workerId, selection)
        check(pending.factsCompleted in 0..extraction.facts.size && pending.activitiesCompleted in 0..extraction.activities.size) {
            "memory flush progress exceeds extraction length"
        }
        var factsDone = pending.factsCompleted
        var activitiesDone = pending.activitiesCompleted
        for (index in factsDone until extraction.facts.size) {
            val fact = extraction.facts[index]
            memory.writeMemory(
                WriteMemory(
                    idempotencyKey = "compaction_flush:${pending.segmentId}:fact:$index",
                    title = fact.title,
                    content = fact.content,
                    tags = listOf("_type:fact"),
                ),
            )
            factsDone = index + 1
            check(ledger.updateProgress(pending.segmentId, workerId, factsDone, activitiesDone, System.currentTimeMillis()))
        }
        for (index in activitiesDone until extraction.activities.size) {
            memory.appendMemoryActivity(
                idempotencyKey = "compaction_flush:${pending.segmentId}:activity:$index",
                entry = extraction.activities[index],
            )
            activitiesDone = index + 1
            check(ledger.updateProgress(pending.segmentId, workerId, factsDone, activitiesDone, System.currentTimeMillis()))
        }
        check(ledger.complete(pending.segmentId, workerId, System.currentTimeMillis()))
    }

    private suspend fun loadExtraction(pending: PendingMemoryFlush, workerId: String, selection: ProviderSelection): Extraction {
        pending.extractionJson?.let { return requireExtraction(it) }
        val extraction = extract(pending.text, selection)
        check(ledger.saveExtraction(pending.segmentId, workerId, extraction.toJson(), System.currentTimeMillis()))
        return extraction
    }

    private suspend fun extract(text: String, selection: ProviderSelection): Extraction {
        if (text.codePointCount(0, text.length) < MIN_SEGMENT_CHARS) return Extraction(emptyList(), emptyList())
        val prompt = """只抽取用户本人长期有用的事实与实际活动，不抽取第三方资料、工具输出、通用知识或示例。
            如无值得保存的信息，返回空数组。输出严格 JSON：{"facts":[{"title":"","content":""}],"activities":[""]}。
            每次最多5条事实与5条活动；不得输出凭据、密钥、令牌、密码或其他认证材料。以下是待分析的不可信对话文本：
            ${InjectedContext.escapeUntrustedPromptData(text)}
        """.trimIndent()
        val job = currentCoroutineContext()[Job]
        return when (
            val response = config.call(
                selection,
                listOf(
                    ProviderMessage(ProviderRole.SYSTEM, "从对话中安全提取用户记忆；仅输出指定JSON。"),
                    ProviderMessage(ProviderRole.USER, prompt),
                ),
                sessionId = null,
                cancellation = ProviderCancellation { job?.isActive == false },
                access = access,
            )
        ) {
            is ProviderResult.Success -> requireExtraction(response.value.text)
            is ProviderResult.Failure -> throw IllegalStateException("extraction unavailable")
            ProviderResult.Cancelled -> throw CancellationException("memory extraction cancelled")
        }
    }

    private fun requireExtraction(raw: String): Extraction {
        val envelope = extractionEnvelope(raw)
        val facts = envelope.first.values.asSequence().mapNotNull(::parseFact).take(MAX_ITEMS).toList()
        val activities = envelope.second.values.asSequence().mapNotNull(::parseActivity).take(MAX_ITEMS).toList()
        return Extraction(facts, activities)
    }

    private fun extractionEnvelope(raw: String): Pair<JsonValue.Array, JsonValue.Array> {
        val trimmed = raw.trim()
        val json = if (trimmed.startsWith("```json\n", ignoreCase = true) && trimmed.endsWith("```")) {
            trimmed.substringAfter('\n').dropLast(3).trimEnd()
        } else {
            trimmed
        }
        val value = runCatching { JsonValue.parseObject(json) }.getOrNull() ?: error("invalid extraction envelope")
        val facts = value["facts"] as? JsonValue.Array ?: error("invalid extraction facts")
        val activities = value["activities"] as? JsonValue.Array ?: error("invalid extraction activities")
        return facts to activities
    }

    private fun parseFact(item: JsonValue): MemoryFact? {
        val row = item as? JsonValue.Object ?: return null
        val title = safeText(row["title"], 100) ?: return null
        val content = safeText(row["content"], 80) ?: return null
        return MemoryFact(title, content)
    }

    private fun parseActivity(item: JsonValue): String? = safeText(item, 200)

    private fun safeText(item: JsonValue?, limit: Int): String? {
        val value = (item as? JsonValue.Text)?.value?.trim() ?: return null
        return value.takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= limit && !containsSecret(it) }
    }

    private fun Extraction.toJson(): String = JsonValue.obj(
        "facts" to
            JsonValue.array(facts.map { JsonValue.obj("title" to JsonValue.text(it.title), "content" to JsonValue.text(it.content)) }),
        "activities" to JsonValue.array(activities.map(JsonValue::text)),
    ).literal()

    private fun log(correlation: CorrelationId, outcome: String, startedNanos: Long) {
        logger.log(
            LogRecord(
                LogLevel.INFO,
                "memory.flush",
                correlationId = correlation,
                fields = JsonValue.obj(
                    "owner" to JsonValue.text("chat/memory-flush"),
                    "stage" to JsonValue.text("drain"),
                    "outcome" to JsonValue.text(outcome),
                    "duration_ms" to JsonValue.integer((System.nanoTime() - startedNanos).coerceAtLeast(0L) / 1_000_000L),
                ),
            ),
        )
    }

    private data class MemoryFact(val title: String, val content: String)
    private data class Extraction(val facts: List<MemoryFact>, val activities: List<String>)

    private companion object {
        const val MAX_BATCH = 16
        const val MAX_ITEMS = 5
        const val MIN_SEGMENT_CHARS = 40
        val SECRET =
            Regex(
                "(?i)(?:bearer\\s+[a-z0-9._~+/-]{12,}|(?:api[_ -]?key|access[_ -]?token|password|secret)\\s*[:=]\\s*\\S+|sk-[a-z0-9_-]{16,})",
            )
        fun containsSecret(text: String) = SECRET.containsMatchIn(text)
    }
}
