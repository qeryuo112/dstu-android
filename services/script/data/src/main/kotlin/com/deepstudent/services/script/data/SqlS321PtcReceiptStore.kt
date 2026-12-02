package com.deepstudent.services.script.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.api.ScriptLimits
import com.deepstudent.services.script.backend.ScriptFailureRecord
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptReceiptCodec
import com.deepstudent.services.script.backend.ScriptReceiptStore
import com.deepstudent.services.script.backend.ScriptTerminalState

/** Stage-private local store; the caller owns this database and supplies trusted task scope. */
class SqlS321PtcReceiptStore(private val database: SqlDatabase) : ScriptReceiptStore by SqlScriptReceiptStore(database) {
    init {
        database.transaction {
            execute(ATTEMPTS_SCHEMA)
            execute(RESULTS_SCHEMA)
        }
    }

    override suspend fun commit(receipt: ScriptReceipt) {
        commit(receipt, ScriptLimits.DEFAULT_MAX_RESULT_BYTES)
    }

    fun commit(receipt: ScriptReceipt, maxResultBytes: Int, cancelled: () -> Boolean = { false }): ScriptReceipt {
        require(maxResultBytes in 1..ScriptLimits.DEFAULT_MAX_RESULT_BYTES) { "invalid PTC result budget" }
        val input = ScriptReceiptCodec.encode(receipt) + "\u0000" + receipt.result?.literal().orEmpty()
        val fingerprint = Digests.sha256HexUtf8(input)
        val cancellation = { receipt.state != ScriptTerminalState.CANCELLED && cancelled() }
        return try {
            database.transaction {
                replay(receipt, fingerprint)?.let { return@transaction it }
                if (cancellation()) return@transaction persist(Pending(cancelled(receipt)), fingerprint)
                val committed = persist(prepare(receipt, maxResultBytes), fingerprint)
                if (cancellation()) throw CommitCancelled()
                committed
            }
        } catch (_: CommitCancelled) {
            // A cancellation before the transaction's commit boundary rolls the entire fact back.
            database.transaction {
                replay(receipt, fingerprint) ?: persist(Pending(cancelled(receipt)), fingerprint)
            }
        }
    }

    fun readPage(
        taskId: TaskId,
        generation: Long,
        sealedHandle: JsonValue.Object,
        offset: Long = 0,
        limit: Int = S321PtcResultPages.DEFAULT_LIMIT,
    ): JsonValue.Object? {
        require(generation > 0) { "invalid task generation" }
        require(offset >= 0) { "offset must be non-negative" }
        require(limit > 0) { "limit must be positive" }
        val handle = S321PtcHandle.parse(sealedHandle) ?: return null
        val bytes = database.readSnapshot {
            val receipt = runCatching { scriptReceipt(taskId, generation) }.getOrNull() ?: return@readSnapshot null
            if (receipt.taskId != taskId || receipt.generation != generation) return@readSnapshot null
            sealedBytes(receipt, handle)
        } ?: return null
        return S321PtcResultPages.page(bytes, handle.sha256, offset, limit)
    }

    private fun SqlOperations.replay(receipt: ScriptReceipt, fingerprint: String): ScriptReceipt? {
        val prior = scriptReceiptForCommit(receipt) ?: return null
        val priorInput = query("SELECT input_sha256 FROM s321_ptc_attempts WHERE fact_id = ?", listOf(text(prior.factId))) {
            it.text(0)
        }.singleOrNull()
        check(prior.factId == receipt.factId && priorInput == fingerprint) { "PTC attempt conflict" }
        verifySeal(prior)
        return prior
    }

    private fun SqlOperations.persist(pending: Pending, fingerprint: String): ScriptReceipt {
        val receipt = pending.receipt
        insertScriptReceipt(receipt)
        execute(
            "INSERT INTO s321_ptc_attempts(fact_id, input_sha256) VALUES (?, ?)",
            listOf(text(receipt.factId), text(fingerprint)),
        )
        pending.bytes?.let {
            execute("INSERT INTO s321_ptc_results(fact_id, payload) VALUES (?, ?)", listOf(text(receipt.factId), SqlValue.Blob(it)))
        }
        val stored = checkNotNull(replay(receipt, fingerprint)) { "PTC receipt was not persisted" }
        check(stored == receipt) { "PTC receipt readback mismatch" }
        return stored
    }

    private fun SqlReadOperations.verifySeal(receipt: ScriptReceipt) {
        val materialized = (receipt.result as? JsonValue.Object)?.get("result_materialized") == JsonValue.bool(true)
        if (!materialized) return
        val json = (receipt.result as JsonValue.Object)["object_handle"] as? JsonValue.Object
        val handle = json?.let(S321PtcHandle::parse)
        check(handle != null && sealedBytes(receipt, handle) != null) { "PTC result was not sealed" }
    }

    private fun SqlReadOperations.sealedBytes(receipt: ScriptReceipt, handle: S321PtcHandle): ByteArray? {
        if (receipt.state != ScriptTerminalState.COMPLETED) return null
        val result = receipt.result as? JsonValue.Object ?: return null
        if (result["result_materialized"] != JsonValue.bool(true) || result["object_handle"] != handle.json() ||
            result["result_bytes"] != JsonValue.integer(handle.size.toLong())
        ) {
            return null
        }
        return query(
            "SELECT p.payload FROM s321_ptc_results p JOIN script_receipts r ON r.fact_id = p.fact_id " +
                "WHERE r.fact_id = ? AND r.task_id = ? AND r.generation = ? AND r.state = 'COMPLETED' AND length(p.payload) = ?",
            listOf(text(receipt.factId), text(receipt.taskId.value), integer(receipt.generation), integer(handle.size.toLong())),
        ) { it.blob(0) }.singleOrNull()?.takeIf(handle::matches)
    }

    private fun prepare(receipt: ScriptReceipt, maxResultBytes: Int): Pending {
        if (receipt.state != ScriptTerminalState.COMPLETED) return Pending(receipt)
        val value = checkNotNull(receipt.result) { "completed PTC result is missing" }
        val printed = S321PtcResultJson.print(value, maxResultBytes) ?: return Pending(
            terminal(receipt, ScriptTerminalState.FAILED, ScriptFailureKind.RESULT_LIMIT, "PTC result exceeds the result budget"),
        )
        val chars = printed.text.codePointCount(0, printed.text.length)
        if (chars <= INLINE_CHARS) {
            val inline = JsonValue.Object.Builder().put("result_materialized", false).put("result", value).build()
            return Pending(receipt.copy(content = receipt.content.copy(result = inline)))
        }
        return materialized(receipt, printed, chars)
    }

    private fun materialized(receipt: ScriptReceipt, printed: S321PtcResultJson.Printed, chars: Int): Pending {
        val handle = S321PtcHandle.from(printed.bytes)
        val envelope = JsonValue.Object.Builder()
            .put("result_materialized", true)
            .put("object_handle", handle.json())
            .put("result_bytes", handle.size)
            .put("result_chars", chars)
            .put("preview", printed.text.substring(0, printed.text.offsetByCodePoints(0, PREVIEW_CHARS)))
            .build()
        return Pending(receipt.copy(content = receipt.content.copy(result = envelope)), printed.bytes)
    }

    private fun cancelled(receipt: ScriptReceipt): ScriptReceipt =
        terminal(receipt, ScriptTerminalState.CANCELLED, ScriptFailureKind.CANCELLED, "script task cancelled")

    private fun terminal(receipt: ScriptReceipt, state: ScriptTerminalState, kind: ScriptFailureKind, message: String): ScriptReceipt =
        receipt.copy(
            state = state,
            receipt = "ptc:${state.name.lowercase()}:${receipt.callsUsed}:" + Digests.sha256HexUtf8(kind.name).take(16),
            content = receipt.content.copy(result = null, failure = ScriptFailureRecord(kind, message)),
        )

    private data class Pending(val receipt: ScriptReceipt, val bytes: ByteArray? = null)
    private class CommitCancelled : RuntimeException()

    private companion object {
        const val INLINE_CHARS = 4_096
        const val PREVIEW_CHARS = 2_048

        fun text(value: String) = SqlValue.Text(value)
        fun integer(value: Long) = SqlValue.Integer(value)

        val ATTEMPTS_SCHEMA = """
            CREATE TABLE IF NOT EXISTS s321_ptc_attempts (
                fact_id TEXT PRIMARY KEY NOT NULL REFERENCES script_receipts(fact_id),
                input_sha256 TEXT NOT NULL CHECK(length(input_sha256) = 64)
            )
        """.trimIndent()
        val RESULTS_SCHEMA = """
            CREATE TABLE IF NOT EXISTS s321_ptc_results (
                fact_id TEXT PRIMARY KEY NOT NULL REFERENCES script_receipts(fact_id),
                payload BLOB NOT NULL CHECK(length(payload) BETWEEN 1 AND ${ScriptLimits.DEFAULT_MAX_RESULT_BYTES})
            )
        """.trimIndent()
    }
}
