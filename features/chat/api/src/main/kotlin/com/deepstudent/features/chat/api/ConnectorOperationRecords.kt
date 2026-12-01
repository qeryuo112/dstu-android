package com.deepstudent.features.chat.api

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue

/**
 * The exact preview bytes the frozen desktop ledger persists and hashes.
 *
 * `parseDraft` returns an object whose `JSON.stringify` is used verbatim both as `preview_json`
 * and as the input to `sha256`, so the confirmation binds to the bytes the user reviewed. This
 * type keeps the caller-supplied serialized text unchanged and only parses it to prove it is an
 * object; the ledger never re-serializes, sorts, or re-encodes the preview.
 */
class ConnectorPreviewJson private constructor(
    /** Verbatim serialized text, byte-for-byte the frozen preview the caller produced. */
    val serialized: String,
    /** Structural view for reads; never written back over [serialized]. */
    val value: JsonValue.Object,
    /** `sha256` of [serialized]'s UTF-8 bytes, not of a canonical re-encoding. */
    val sha256: String,
) {
    companion object {
        fun parse(serialized: String): ConnectorPreviewJson = ConnectorPreviewJson(
            serialized = serialized,
            value = JsonValue.parseObject(serialized, "connector preview"),
            sha256 = Digests.sha256HexUtf8(serialized),
        )
    }
}

/** Connector binding columns shared by drafts and read records. */
data class ConnectorDestination(
    val providerId: String,
    val capability: String?,
    val action: String,
    val accountId: String?,
    val capabilityFingerprint: String?,
)

/** Lifecycle timestamps; [expiresAtMs] is the exact i64 TTL (NULL or negative never expires). */
data class ConnectorOperationTiming(
    val createdAt: String,
    val confirmedAt: String?,
    val submittedAt: String?,
    val resolvedAt: String?,
    val expiresAtMs: Long?,
)

/** Preview digest, submission binding, and terminal outcome columns. */
data class ConnectorOperationPayload(
    val previewSha256: String?,
    val requestPayloadHash: String?,
    val idempotencyKey: String,
    val preview: ConnectorPreviewJson?,
    val externalOperationId: String?,
    val evidence: JsonValue?,
    val error: String?,
)
