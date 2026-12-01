package com.deepstudent.features.chat.data

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ConnectorDestination
import com.deepstudent.features.chat.api.ConnectorOperation
import com.deepstudent.features.chat.api.ConnectorOperationPayload
import com.deepstudent.features.chat.api.ConnectorOperationState
import com.deepstudent.features.chat.api.ConnectorOperationTiming
import com.deepstudent.features.chat.api.ConnectorPreviewJson
import com.deepstudent.features.chat.api.canTransitionConnectorOperation
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue

/** Frozen column order of `connector_operations` (V20260907); `SELECT *` is never used. */
internal const val CONNECTOR_OPERATION_COLUMNS =
    "operation_id,session_id,provider_id,capability,action,preview_sha256,request_payload_hash," +
        "idempotency_key,state,external_operation_id,account_id,capability_fingerprint,preview_json," +
        "expires_at_ms,created_at,confirmed_at,submitted_at,resolved_at,error,evidence_json"

private const val COLUMN_OPERATION_ID = 0
private const val COLUMN_SESSION_ID = 1
private const val COLUMN_STATE = 8
private const val COLUMN_PREVIEW_SHA = 5

internal fun connectorOperationError(code: String, message: String): Nothing = throw DstuException(DstuError.validation(code, message))

internal fun connectorOperationConflict(code: String, message: String): Nothing = throw DstuException(DstuError.conflict(code, message))

/** `SELECT changes()` on the same connection as the conditional UPDATE. */
internal fun SqlOperations.changes(): Int = query("SELECT changes()") { it.long(0) }.single().toInt()

/** Legal predecessor states for a conditional UPDATE, ordered as the frozen enum. */
internal fun ConnectorOperationState.predecessorsSql(): String = ConnectorOperationState.entries
    .filter { canTransitionConnectorOperation(it, this) }
    .joinToString(", ") { "'${it.wire}'" }

internal fun connectorOperationRow(row: SqlRow): ConnectorOperation {
    val rawState = row.text(COLUMN_STATE)
    val state = ConnectorOperationState.fromWire(rawState)
        ?: connectorOperationError("CONNECTOR_OPERATION_STATE_INVALID", "connector operation state is not a frozen value")
    return ConnectorOperation(
        operationId = row.text(COLUMN_OPERATION_ID),
        sessionId = row.text(COLUMN_SESSION_ID),
        destination = ConnectorDestination(
            providerId = row.text(2),
            capability = row.textOrNull(3),
            action = row.text(4),
            accountId = row.textOrNull(10),
            capabilityFingerprint = row.textOrNull(11),
        ),
        state = state,
        timing = ConnectorOperationTiming(
            createdAt = row.text(14),
            confirmedAt = row.textOrNull(15),
            submittedAt = row.textOrNull(16),
            resolvedAt = row.textOrNull(17),
            expiresAtMs = row.longOrNull(13),
        ),
        payload = ConnectorOperationPayload(
            previewSha256 = row.textOrNull(COLUMN_PREVIEW_SHA),
            requestPayloadHash = row.textOrNull(6),
            idempotencyKey = row.text(7),
            preview = row.previewOrNull(12),
            externalOperationId = row.textOrNull(9),
            evidence = row.jsonOrNull(19),
            error = row.textOrNull(18),
        ),
    )
}

private fun SqlRow.textOrNull(index: Int): String? = if (isNull(index)) null else text(index)

private fun SqlRow.longOrNull(index: Int): Long? = if (isNull(index)) null else long(index)

/** Stored JSON is projected back structurally; an unparsable column is a corrupted ledger row. */
private fun SqlRow.jsonOrNull(index: Int): JsonValue? {
    if (isNull(index)) return null
    return try {
        JsonValue.parse(text(index))
    } catch (_: Exception) {
        connectorOperationError("CONNECTOR_OPERATION_COLUMN_INVALID", "connector operation JSON column is not valid JSON")
    }
}

/**
 * The stored preview column is projected back with its original bytes intact. A legacy row keeps
 * the digest it was written with — [ConnectorOperationPayload.previewSha256] comes from the column,
 * not from re-hashing here — and the parsed structure is only a view.
 */
private fun SqlRow.previewOrNull(index: Int): ConnectorPreviewJson? {
    if (isNull(index)) return null
    return try {
        ConnectorPreviewJson.parse(text(index))
    } catch (_: Exception) {
        connectorOperationError("CONNECTOR_OPERATION_COLUMN_INVALID", "connector operation preview is not a JSON object")
    }
}

internal fun textOrNull(value: String?): SqlValue = value?.let(SqlValue::Text) ?: SqlValue.Null

internal fun longOrNull(value: Long?): SqlValue = value?.let(SqlValue::Integer) ?: SqlValue.Null
