package com.deepstudent.features.chat.data

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBudgetConsumption
import com.deepstudent.features.chat.api.ChatBudgetPolicy
import com.deepstudent.features.chat.api.ChatBudgetSnapshot
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatRunBudgetPayload
import com.deepstudent.features.chat.api.ChatTreeUsage
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.putUnsigned
import com.deepstudent.features.chat.api.readUnsigned
import com.deepstudent.features.chat.backend.application.ChatSubagentAllowance
import com.deepstudent.features.chat.backend.application.ChatSubagentAllowanceRequest
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import java.time.Duration
import java.time.Instant

internal class SqlChatBudget(private val policy: ChatBudgetPolicy) {
    fun initialize(db: SqlDatabase) {
        db.execute(
            """CREATE TABLE IF NOT EXISTS __android_chat_budget(
                root_id TEXT PRIMARY KEY NOT NULL, limits_json TEXT NOT NULL, rounds INTEGER NOT NULL,
                cost_micros_usd INTEGER NOT NULL, cost_unknown INTEGER NOT NULL CHECK (cost_unknown IN (0,1)),
                active_task TEXT, active_generation INTEGER, active_pricing TEXT,
                UNIQUE(active_task, active_generation))""",
        )
    }

    fun reserve(db: SqlOperations, limits: ChatRunBudget, attempt: ChatBudgetAttempt, at: Instant) {
        val root = limits.rootId
        val stored = db.readLocal(root)
        if (stored?.active == attempt) return
        if (stored?.active != null) throw DstuException(DstuError.conflict("CHAT_BUDGET_IN_USE", "chat budget already has an active call"))
        val snapshot = db.readSnapshot(root, stored?.limits ?: limits, stored?.spent, at)
        val requestedPricing = snapshot.limits.copy(pricing = limits.pricing)
        val admitted = policy.reserve(snapshot.copy(limits = requestedPricing), at)
        db.writeBudget(admitted.copy(limits = snapshot.limits), attempt, limits, at)
    }

    fun reserveContinuation(db: SqlOperations, attempt: ChatBudgetAttempt, observed: ChatTurnUsage?, at: Instant) {
        val snapshot = db.activeSnapshot(attempt, at)
        val admitted = policy.reserve(projectObserved(snapshot, observed, at), at)
        db.writeRoundReservation(snapshot, admitted, at)
    }

    fun reserveSubagentAllowance(
        db: SqlOperations,
        attempt: ChatBudgetAttempt,
        request: ChatSubagentAllowanceRequest,
        observed: ChatTurnUsage?,
        at: Instant,
    ): ChatSubagentAllowance {
        val snapshot = db.activeSnapshot(attempt, at) { subagentBudgetDenied("REQUIRED") }
        val projected = projectObserved(snapshot, observed, at)
        val admitted = policy.reserve(projected, at)
        val allowance = admitted.subagentAllowance(request, at)
        db.writeRoundReservation(snapshot, admitted, at)
        return allowance
    }

    private fun projectObserved(snapshot: ChatBudgetSnapshot, observed: ChatTurnUsage?, at: Instant): ChatBudgetSnapshot {
        if (observed?.promptTokens == null || observed.completionTokens == null) {
            throw DstuException(
                DstuError.unavailable("CHAT_BUDGET_USAGE_MISSING", "chat continuation requires input and output token counts"),
            )
        }
        return policy.settle(snapshot, observed, snapshot.limits.pricing, at).snapshot
    }

    private fun SqlOperations.writeRoundReservation(snapshot: ChatBudgetSnapshot, admitted: ChatBudgetSnapshot, at: Instant) {
        val root = snapshot.limits.rootId
        execute("UPDATE __android_chat_budget SET rounds=? WHERE root_id=?", listOf(integer(admitted.spent.rounds), text(root)))
        updateTree(root, snapshot.tree.copy(wallClockSecs = admitted.tree.wallClockSecs), at)
    }

    fun reserveToolBatch(db: SqlOperations, attempt: ChatBudgetAttempt, count: Int, at: Instant) {
        val snapshot = db.activeSnapshot(attempt, at)
        db.writeToolReservation(snapshot, policy.reserveToolBatch(snapshot, count, at), at)
    }

    fun reservePtcAllowance(db: SqlOperations, attempt: ChatBudgetAttempt, maxCalls: Int, maxWallMillis: Long, at: Instant): Long {
        require(maxWallMillis in 1..MAX_PTC_WALL_MILLIS) { "invalid PTC wall-time request" }
        val snapshot = db.activeSnapshot(attempt, at)
        val admitted = policy.reserveToolBatch(snapshot, maxCalls, at)
        val limitSecs = snapshot.limits.treeLimits.maxWallClockSecs
        val remainingSecs = limitSecs - minOf(limitSecs, admitted.tree.wallClockSecs)
        val boundedSecs = remainingSecs.coerceAtMost((MAX_PTC_WALL_MILLIS / 1_000 + 1).toULong())
        val remainingMillis = Duration.ofSeconds(boundedSecs.toLong()).minusNanos(at.nano.toLong()).toMillis()
        if (remainingMillis <= 0) {
            throw DstuException(DstuError.unavailable("CHAT_BUDGET_TIME", "chat budget has no time left for PTC"))
        }
        db.writeToolReservation(snapshot, admitted, at)
        return minOf(maxWallMillis, remainingMillis)
    }

    private fun SqlOperations.writeToolReservation(snapshot: ChatBudgetSnapshot, admitted: ChatBudgetSnapshot, at: Instant) {
        val tree = snapshot.tree.copy(toolCalls = admitted.tree.toolCalls, wallClockSecs = admitted.tree.wallClockSecs)
        updateTree(snapshot.limits.rootId, tree, at)
    }

    fun settle(db: SqlOperations, attempt: ChatBudgetAttempt, usage: ChatTurnUsage?, at: Instant): Double? {
        val root = db.activeRoot(attempt) ?: return null
        val stored = checkNotNull(db.readLocal(root))
        val snapshot = db.readSnapshot(root, stored.limits, stored.spent, at)
        val settled = policy.settle(snapshot, usage, stored.activePricing?.pricing, at)
        db.writeBudget(settled.snapshot, null, null, at)
        return settled.estimatedCostUsd
    }

    private fun SqlReadOperations.activeRoot(attempt: ChatBudgetAttempt): String? = query(
        "SELECT root_id FROM __android_chat_budget WHERE active_task=? AND active_generation=?",
        attempt.args(),
    ) { it.text(0) }.singleOrNull()

    private fun SqlReadOperations.activeSnapshot(
        attempt: ChatBudgetAttempt,
        at: Instant,
        missing: () -> Nothing = { error("chat budget attempt is no longer active") },
    ): ChatBudgetSnapshot {
        val root = activeRoot(attempt) ?: missing()
        val stored = checkNotNull(readLocal(root))
        return readSnapshot(root, stored.limits.copy(pricing = stored.activePricing?.pricing), stored.spent, at)
    }

    private fun SqlOperations.updateTree(root: String, tree: ChatTreeUsage, at: Instant) = execute(
        "UPDATE budget_snapshots SET usage_json=?,updated_at=? WHERE root_id=?",
        listOf(json(encodeTreeUsage(tree)), text(at.toString()), text(root)),
    )

    private fun SqlReadOperations.readLocal(root: String) = query(
        """SELECT limits_json,rounds,cost_micros_usd,cost_unknown,active_task,active_generation,active_pricing
           FROM __android_chat_budget WHERE root_id=?""",
        listOf(text(root)),
    ) { row ->
        LocalBudget(
            ChatRunBudgetPayload.decode(JsonValue.parseObject(row.text(0))),
            ChatBudgetConsumption(row.long(1), row.long(2), row.long(3) != 0L),
            if (row.isNull(4)) null else ChatBudgetAttempt(TaskId.parse(row.text(4)), row.long(5)),
            if (row.isNull(6)) null else ChatRunBudgetPayload.decode(JsonValue.parseObject(row.text(6))),
        )
    }.singleOrNull()

    private fun SqlReadOperations.readSnapshot(
        root: String,
        limits: ChatRunBudget,
        local: ChatBudgetConsumption?,
        at: Instant,
    ): ChatBudgetSnapshot {
        val bytes = query(
            "SELECT limits_json,usage_json FROM budget_snapshots WHERE root_id=?",
            listOf(text(root)),
        ) { row -> Pair(row.text(0), row.text(1)) }.singleOrNull()
        if (bytes == null) {
            check(local == null) { "chat budget snapshot missing" }
            return ChatBudgetSnapshot(limits, ChatTreeUsage(createdAtUnix = at.epochSecond), ChatBudgetConsumption())
        }
        val frozenLimits = ChatRunBudgetPayload.decodeTreeLimits(JsonValue.parseObject(bytes.first))
        val tree = decodeTreeUsage(JsonValue.parseObject(bytes.second))
        val spent = local ?: ChatBudgetConsumption(unknownCost = tree.tokensIn != 0uL || tree.tokensOut != 0uL)
        return ChatBudgetSnapshot(limits.copy(treeLimits = frozenLimits), tree, spent)
    }

    private fun SqlOperations.writeBudget(snapshot: ChatBudgetSnapshot, active: ChatBudgetAttempt?, pricing: ChatRunBudget?, at: Instant) {
        val limits = snapshot.limits
        val spent = snapshot.spent
        execute(
            """INSERT INTO budget_snapshots(root_id,limits_json,usage_json,updated_at) VALUES(?,?,?,?)
               ON CONFLICT(root_id) DO UPDATE SET usage_json=excluded.usage_json,updated_at=excluded.updated_at""",
            listOf(
                text(limits.rootId),
                json(ChatRunBudgetPayload.encodeTreeLimits(limits.treeLimits)),
                json(encodeTreeUsage(snapshot.tree)),
                text(at.toString()),
            ),
        )
        execute(
            """INSERT INTO __android_chat_budget VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(root_id) DO UPDATE SET
               rounds=excluded.rounds,cost_micros_usd=excluded.cost_micros_usd,cost_unknown=excluded.cost_unknown,
               active_task=excluded.active_task,active_generation=excluded.active_generation,active_pricing=excluded.active_pricing""",
            listOf(
                text(limits.rootId),
                json(ChatRunBudgetPayload.encode(limits)),
                integer(spent.rounds),
                integer(spent.costMicrosUsd),
                integer(if (spent.unknownCost) 1 else 0),
                text(active?.taskId?.value),
                integer(active?.generation),
                json(pricing?.let(ChatRunBudgetPayload::encode)),
            ),
        )
    }

    private data class LocalBudget(
        val limits: ChatRunBudget,
        val spent: ChatBudgetConsumption,
        val active: ChatBudgetAttempt?,
        val activePricing: ChatRunBudget?,
    )

    private companion object {
        const val MAX_PTC_WALL_MILLIS = 300_000L
    }
}

internal data class ChatBudgetAttempt(val taskId: TaskId, val generation: Long) {
    fun args(): List<SqlValue> = listOf(text(taskId.value), integer(generation))
}

private fun encodeTreeUsage(usage: ChatTreeUsage) = JsonValue.Object.Builder()
    .putUnsigned("toolCalls", usage.toolCalls).putUnsigned("tokensIn", usage.tokensIn)
    .putUnsigned("tokensOut", usage.tokensOut).putUnsigned("wallClockSecs", usage.wallClockSecs)
    .put("createdAtUnix", usage.createdAtUnix).build()

private fun decodeTreeUsage(value: JsonValue.Object) = ChatTreeUsage(
    value.readUnsigned("toolCalls"),
    value.readUnsigned("tokensIn"),
    value.readUnsigned("tokensOut"),
    value.readUnsigned("wallClockSecs"),
    com.deepstudent.core.common.json.JsonFields.integer(value, "createdAtUnix"),
)
