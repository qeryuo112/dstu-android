package com.deepstudent.features.chat.data

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.api.ConnectorConfirm
import com.deepstudent.features.chat.api.ConnectorOperation
import com.deepstudent.features.chat.api.ConnectorOperationDraft
import com.deepstudent.features.chat.api.ConnectorOperationLedger
import com.deepstudent.features.chat.api.ConnectorOperationState
import com.deepstudent.features.chat.api.ConnectorOutcome
import com.deepstudent.features.chat.api.ConnectorRejectReason
import com.deepstudent.features.chat.api.ConnectorResolution
import com.deepstudent.features.chat.api.ConnectorSubmitClaim
import com.deepstudent.features.chat.api.connectorIdempotencyKey
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import java.time.Instant
import java.util.UUID

/**
 * Persisted connector operation ledger over the migrated chat_v2 `connector_operations` table.
 *
 * Every authority transition is one `UPDATE ... WHERE operation_id = ? AND state IN (legal
 * predecessors)` inside the serialized writer transaction, followed by `SELECT changes()` on the
 * same connection. A read-judge-write race therefore cannot smuggle in an illegal transition, and
 * `submitting` is durable before the caller reaches any external side effect.
 *
 * The port never asks the user, performs the provider call, or opens a network connection.
 */
class SqlConnectorOperationLedger(private val database: () -> SqlDatabase, private val logger: Logger = NoopLogger) :
    ConnectorOperationLedger {
    constructor(database: SqlDatabase, logger: Logger = NoopLogger) : this({ database }, logger)

    override fun draft(spec: ConnectorOperationDraft, now: Instant): ConnectorOperation = traced("draft") {
        val destination = spec.destination
        val previewJson = spec.preview.serialized
        val previewSha = spec.preview.sha256
        val key = connectorIdempotencyKey(spec.operationId, previewSha)
        database().transaction {
            execute(
                "INSERT INTO connector_operations(operation_id,session_id,provider_id,capability,action," +
                    "preview_sha256,idempotency_key,state,account_id,capability_fingerprint,preview_json," +
                    "expires_at_ms,created_at) VALUES (?,?,?,?,?,?,?,'draft',?,?,?,?,?)",
                listOf(
                    textOrNull(spec.operationId),
                    textOrNull(spec.sessionId),
                    textOrNull(destination.providerId),
                    textOrNull(destination.capability),
                    textOrNull(destination.action),
                    textOrNull(previewSha),
                    textOrNull(key),
                    textOrNull(destination.accountId),
                    textOrNull(destination.capabilityFingerprint),
                    textOrNull(previewJson),
                    longOrNull(spec.expiresAtMs),
                    textOrNull(databaseTimestamp(now)),
                ),
            )
            requireInScope(this, spec.operationId)
        }
    }

    override fun read(sessionId: String, operationId: String): ConnectorOperation? = traced("read") {
        database().readSnapshot { load(this, operationId)?.takeIf { it.sessionId == sessionId } }
    }

    override fun confirm(sessionId: String, operationId: String, previewSha256: String, now: Instant): ConnectorConfirm =
        traced("confirm") {
            database().transaction {
                val current = scoped(this, sessionId, operationId)
                    ?: return@transaction ConnectorConfirm.Rejected(ConnectorRejectReason.WRONG_SESSION)
                when {
                    current.state != ConnectorOperationState.DRAFT ->
                        ConnectorConfirm.Rejected(ConnectorRejectReason.NOT_DRAFT)

                    current.payload.previewSha256 != previewSha256 ->
                        ConnectorConfirm.Rejected(ConnectorRejectReason.PREVIEW_MISMATCH)

                    expired(current, now) -> ConnectorConfirm.Rejected(ConnectorRejectReason.EXPIRED)

                    else -> {
                        transition(
                            this,
                            operationId,
                            ConnectorOperationState.CONFIRMED,
                            "state = ?, confirmed_at = ?",
                            listOf(textOrNull(ConnectorOperationState.CONFIRMED.wire), textOrNull(databaseTimestamp(now))),
                        )
                        ConnectorConfirm.Confirmed(requireInScope(this, operationId))
                    }
                }
            }
        }

    override fun beginSubmit(
        sessionId: String,
        operationId: String,
        capabilityFingerprint: String?,
        requestPayloadHash: String,
        now: Instant,
    ): ConnectorSubmitClaim = traced("begin_submit") {
        database().transaction {
            val current = scoped(this, sessionId, operationId)
                ?: return@transaction ConnectorSubmitClaim.Rejected(ConnectorRejectReason.WRONG_SESSION)
            claim(this, current, capabilityFingerprint, requestPayloadHash, now)
        }
    }

    override fun resolve(
        sessionId: String,
        operationId: String,
        outcome: ConnectorOutcome,
        now: Instant,
        reconcileOwner: Boolean,
    ): ConnectorResolution = traced("resolve") {
        database().transaction {
            val current = scoped(this, sessionId, operationId)
                ?: return@transaction ConnectorResolution.Rejected(ConnectorRejectReason.WRONG_SESSION)
            when {
                current.state == ConnectorOperationState.SUBMITTING -> settle(this, operationId, outcome, now)

                current.state == ConnectorOperationState.OUTCOME_UNKNOWN && reconcileOwner ->
                    settle(this, operationId, outcome, now)

                current.state == ConnectorOperationState.OUTCOME_UNKNOWN ->
                    ConnectorResolution.Rejected(ConnectorRejectReason.OUTCOME_UNKNOWN)

                else -> ConnectorResolution.Rejected(ConnectorRejectReason.NOT_SUBMITTING)
            }
        }
    }

    override fun markUnknown(sessionId: String, operationId: String, note: String): ConnectorResolution = traced("mark_unknown") {
        database().transaction {
            val current = scoped(this, sessionId, operationId)
                ?: return@transaction ConnectorResolution.Rejected(ConnectorRejectReason.WRONG_SESSION)
            if (current.state != ConnectorOperationState.SUBMITTING) {
                return@transaction ConnectorResolution.Rejected(ConnectorRejectReason.NOT_SUBMITTING)
            }
            transition(
                this,
                operationId,
                ConnectorOperationState.OUTCOME_UNKNOWN,
                "state = ?, error = ?",
                listOf(textOrNull(ConnectorOperationState.OUTCOME_UNKNOWN.wire), textOrNull(note)),
            )
            ConnectorResolution.Applied(requireInScope(this, operationId))
        }
    }

    override fun recoverSubmitting(): Int = traced("recover") {
        database().transaction {
            execute(
                "UPDATE connector_operations SET state = ? " +
                    "WHERE state IN (${ConnectorOperationState.OUTCOME_UNKNOWN.predecessorsSql()})",
                listOf(textOrNull(ConnectorOperationState.OUTCOME_UNKNOWN.wire)),
            )
            changes()
        }
    }

    private fun claim(
        ops: SqlOperations,
        current: ConnectorOperation,
        fingerprint: String?,
        payloadHash: String,
        now: Instant,
    ): ConnectorSubmitClaim = when (current.state) {
        ConnectorOperationState.COMMITTED -> replay(current, fingerprint, payloadHash)
        ConnectorOperationState.SUBMITTING -> ConnectorSubmitClaim.Rejected(ConnectorRejectReason.IN_PROGRESS)
        ConnectorOperationState.OUTCOME_UNKNOWN -> ConnectorSubmitClaim.Rejected(ConnectorRejectReason.OUTCOME_UNKNOWN)
        ConnectorOperationState.FAILED -> ConnectorSubmitClaim.Rejected(ConnectorRejectReason.ALREADY_SETTLED)
        ConnectorOperationState.DRAFT -> ConnectorSubmitClaim.Rejected(ConnectorRejectReason.NOT_CONFIRMED)
        ConnectorOperationState.CONFIRMED -> claimConfirmed(ops, current, fingerprint, payloadHash, now)
    }

    private fun claimConfirmed(
        ops: SqlOperations,
        current: ConnectorOperation,
        fingerprint: String?,
        payloadHash: String,
        now: Instant,
    ): ConnectorSubmitClaim = when {
        current.destination.capabilityFingerprint != fingerprint ->
            ConnectorSubmitClaim.Rejected(ConnectorRejectReason.BINDING_MISMATCH)

        expired(current, now) -> ConnectorSubmitClaim.Rejected(ConnectorRejectReason.EXPIRED)

        else -> {
            transition(
                ops,
                current.operationId,
                ConnectorOperationState.SUBMITTING,
                "state = ?, submitted_at = ?, request_payload_hash = ?",
                listOf(
                    textOrNull(ConnectorOperationState.SUBMITTING.wire),
                    textOrNull(databaseTimestamp(now)),
                    textOrNull(payloadHash),
                ),
            )
            ConnectorSubmitClaim.Claimed(requireInScope(ops, current.operationId))
        }
    }

    /**
     * Only the same account binding and the same request payload replay the stored receipt.
     * Anything else is refused so a second external call can never happen.
     */
    private fun replay(current: ConnectorOperation, fingerprint: String?, payloadHash: String): ConnectorSubmitClaim =
        if (current.destination.capabilityFingerprint == fingerprint && current.payload.requestPayloadHash == payloadHash) {
            ConnectorSubmitClaim.AlreadyCommitted(current)
        } else {
            ConnectorSubmitClaim.Rejected(ConnectorRejectReason.BINDING_MISMATCH)
        }

    private fun settle(ops: SqlOperations, operationId: String, outcome: ConnectorOutcome, now: Instant): ConnectorResolution {
        val assignments: String
        val params: List<SqlValue>
        when (outcome) {
            is ConnectorOutcome.Committed -> {
                assignments = "state = ?, resolved_at = ?, external_operation_id = ?, evidence_json = ?, error = NULL"
                params = listOf(
                    textOrNull(ConnectorOperationState.COMMITTED.wire),
                    textOrNull(databaseTimestamp(now)),
                    textOrNull(outcome.externalOperationId),
                    textOrNull(outcome.evidence.canonical()),
                )
            }

            is ConnectorOutcome.Failed -> {
                assignments = "state = ?, resolved_at = ?, error = ?"
                params = listOf(
                    textOrNull(ConnectorOperationState.FAILED.wire),
                    textOrNull(databaseTimestamp(now)),
                    textOrNull(outcome.error),
                )
            }
        }
        // Reconcile-owner settlement may start from `outcome_unknown`; the guard covers both
        // legal predecessors, so a non-owner path is already filtered out by the caller.
        transition(
            ops,
            operationId,
            if (outcome is ConnectorOutcome.Committed) ConnectorOperationState.COMMITTED else ConnectorOperationState.FAILED,
            assignments,
            params,
        )
        return ConnectorResolution.Applied(requireInScope(ops, operationId))
    }

    /** Conditional transition with the legal-predecessor guard and same-connection change count. */
    private fun transition(
        ops: SqlOperations,
        operationId: String,
        to: ConnectorOperationState,
        assignments: String,
        params: List<SqlValue>,
    ) {
        val sql = "UPDATE connector_operations SET $assignments " +
            "WHERE operation_id = ? AND state IN (${to.predecessorsSql()})"
        ops.execute(sql, params + textOrNull(operationId))
        if (ops.changes() == 0) {
            connectorOperationConflict(
                "CONNECTOR_OPERATION_STATE_CONFLICT",
                "connector operation is not in a legal predecessor state",
            )
        }
    }

    private fun requireInScope(ops: SqlReadOperations, operationId: String): ConnectorOperation = load(ops, operationId)
        ?: connectorOperationError("CONNECTOR_OPERATION_WRITE_FAILED", "connector operation was not readable")

    /** Loads without the session filter so the caller can report "wrong session" explicitly. */
    private fun load(ops: SqlReadOperations, operationId: String): ConnectorOperation? = ops.query(
        "SELECT $CONNECTOR_OPERATION_COLUMNS FROM connector_operations WHERE operation_id = ?",
        listOf(textOrNull(operationId)),
        ::connectorOperationRow,
    ).singleOrNull()

    /**
     * Session-scoped lookup inside a granted write transaction. A caller bound to another session
     * must never observe or mutate the operation, so it is reported as absent.
     */
    private fun scoped(ops: SqlReadOperations, sessionId: String, operationId: String): ConnectorOperation? =
        load(ops, operationId)?.takeIf { it.sessionId == sessionId }

    /** Frozen `operationExpired`: an absent or negative expiry never expires. */
    private fun expired(operation: ConnectorOperation, now: Instant): Boolean {
        val expiresAtMs = operation.timing.expiresAtMs ?: return false
        if (expiresAtMs < 0) return false
        return expiresAtMs <= now.toEpochMilli()
    }

    private fun <T> traced(stage: String, block: () -> T): T {
        val correlation = CorrelationId.parse(UUID.randomUUID().toString())
        val started = System.nanoTime()
        return try {
            block().also { trace(stage, "completed", started, correlation) }
        } catch (failure: Exception) {
            trace(stage, "failed", started, correlation)
            throw failure
        }
    }

    private fun trace(stage: String, outcome: String, started: Long, correlation: CorrelationId) {
        val fields = JsonValue.Object.Builder()
            .put("owner", "chat/connector")
            .put("stage", stage)
            .put("outcome", outcome)
            .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L)
            .build()
        runCatching { logger.log(LogRecord(LogLevel.INFO, "chat.connector.$stage", correlationId = correlation, fields = fields)) }
    }
}
