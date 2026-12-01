package com.deepstudent.features.chat.data

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ConnectorConfirm
import com.deepstudent.features.chat.api.ConnectorDestination
import com.deepstudent.features.chat.api.ConnectorOperationDraft
import com.deepstudent.features.chat.api.ConnectorOperationLedger
import com.deepstudent.features.chat.api.ConnectorOperationState
import com.deepstudent.features.chat.api.ConnectorOutcome
import com.deepstudent.features.chat.api.ConnectorPreviewJson
import com.deepstudent.features.chat.api.ConnectorRejectReason
import com.deepstudent.features.chat.api.ConnectorResolution
import com.deepstudent.features.chat.api.ConnectorSubmitClaim
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * S3.17 connector ledger contract, exercised against the real migrated chat_v2 file.
 * Expected values come from the frozen desktop ledger (dstu-node e6b2657).
 */
class SqlConnectorOperationLedgerTest {
    private val root = Files.createTempDirectory("s317-connector-ledger-").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val source = MigrationSource { project.resolve(it).readBytes() }
    private val chatFile = File(root, "chat_v2.db")

    private val now = Instant.parse("2026-11-30T04:00:00Z")
    private val sessionA = "session-a"
    private val sessionB = "session-b"
    private val provider = "google-work"
    private val capability = "mail"
    private val action = "send"
    private val fingerprint = "f".repeat(64)
    private val payloadHash = "9".repeat(64)
    private val previewBytes =
        """{"acl":{"scope":"private"},"action":"send","capability":"mail","custom_field":{"nested":[1,2]},""" +
            """"provider_id":"google-work","recipients":["a@example.test"]}"""
    private val previewSha = "22a1f0023e3876a8edd110a0988fd2480c715ab7cea022b8fd48da53f89adbf7"
    private val idempotency = "e82ed5c2343fcb5f35faf4835e847ac5bb308b593c077eafd44a552940a2b123"
    private val expiry = now.toEpochMilli() + 3_600_000

    /**
     * Frozen desktop `JSON.stringify(parseDraft(...))`: the `parseDraft` key order, hashed as one
     * UTF-8 string. The expected digest and idempotency key below come from Node's `JSON.stringify`
     * over the same object, not from any Kotlin canonical encoder.
     */
    private val frozenPreviewBytes =
        """{"provider_id":"google-work","capability":"mail","action":"send","recipients":["a@example.test"],""" +
            """"timezone":"not_applicable","conflicts":[],"destination":null,"acl":{"scope":"private"},""" +
            """"attachments":[],"payload":{"z":"粤𠮷","a":1}}"""
    private val frozenPreviewSha = "924629c6a7c1841d1ae13e95f5f51edafc515d1f3cfbe634940d1e741805d9cb"
    private val frozenIdempotency = "c9dde7de767644b79cf104fc13464fa018305d1b0d30cc898c69a9096619d12a"

    /** Digest of the same object re-serialized with sorted keys: the old, wrong binding. */
    private val frozenCanonicalSha = "ed8922032787ab6587ebb179630f879f55e7f8243c101077228c6238041f581c"
    private val frozenOperationId = "connector-op-frozen-bytes"

    @After fun cleanup() {
        root.deleteRecursively()
    }

    private fun open(): SqlDatabase = DatabaseFactory.openShared(chatFile, SharedDatabase.CHAT_V2, source)

    private fun ledger(db: SqlDatabase): ConnectorOperationLedger = SqlConnectorOperationLedger(db)

    private fun draft(
        operationId: String = "connector-op-1",
        session: String = sessionA,
        expiresAtMs: Long? = expiry,
    ): ConnectorOperationDraft = ConnectorOperationDraft(
        operationId = operationId,
        sessionId = session,
        destination = ConnectorDestination(
            providerId = provider,
            capability = capability,
            action = action,
            accountId = "acct-1",
            capabilityFingerprint = fingerprint,
        ),
        preview = ConnectorPreviewJson.parse(previewBytes),
        expiresAtMs = expiresAtMs,
    )

    private fun frozenDraft(): ConnectorOperationDraft = ConnectorOperationDraft(
        operationId = frozenOperationId,
        sessionId = sessionA,
        destination = ConnectorDestination(provider, capability, action, "acct-1", fingerprint),
        preview = ConnectorPreviewJson.parse(frozenPreviewBytes),
        expiresAtMs = expiry,
    )

    private fun SqlDatabase.scalar(sql: String): String = query(sql) { if (it.isNull(0)) "NULL" else it.text(0) }.single()
    private fun SqlDatabase.scalarLong(sql: String): Long = query(sql) { it.long(0) }.single()
    private fun SqlDatabase.stateOf(operationId: String): String =
        scalar("SELECT state FROM connector_operations WHERE operation_id='$operationId'")

    private fun confirmed(db: SqlDatabase, operationId: String = "connector-op-1"): ConnectorOperationLedger {
        val ledger = ledger(db)
        ledger.draft(draft(operationId), now)
        assertTrue(ledger.confirm(sessionA, operationId, previewSha, now.plusSeconds(30)) is ConnectorConfirm.Confirmed)
        return ledger
    }

    private fun claimed(ledger: ConnectorOperationLedger, operationId: String): ConnectorSubmitClaim =
        ledger.beginSubmit(sessionA, operationId, fingerprint, payloadHash, now.plusSeconds(60))

    @Test fun draftPersistsSystemKeyAndExactI64UnderOriginalColumns() {
        open().use { db ->
            val operation = ledger(db).draft(draft(), now)
            assertEquals(ConnectorOperationState.DRAFT, operation.state)
            assertEquals(idempotency, operation.payload.idempotencyKey)
            assertEquals(previewSha, operation.payload.previewSha256)
            assertEquals(expiry, operation.timing.expiresAtMs)

            // The row is read back through the frozen columns, not a reserialized projection.
            assertEquals("draft", db.stateOf("connector-op-1"))
            assertEquals(idempotency, db.scalar("SELECT idempotency_key FROM connector_operations"))
            assertEquals(previewSha, db.scalar("SELECT preview_sha256 FROM connector_operations"))
            assertEquals(expiry, db.scalarLong("SELECT expires_at_ms FROM connector_operations"))
            assertEquals(previewBytes, db.scalar("SELECT preview_json FROM connector_operations"))
            assertEquals("NULL", db.scalar("SELECT error FROM connector_operations"))
            assertNull(operation.payload.requestPayloadHash)
            assertEquals("+00:00", operation.timing.createdAt.takeLast(6))
        }
    }

    @Test fun readIsSessionScopedAndUnknownOperationIsAbsent() {
        open().use { db ->
            val ledger = ledger(db)
            ledger.draft(draft(), now)
            assertEquals("connector-op-1", ledger.read(sessionA, "connector-op-1")?.operationId)
            assertNull(ledger.read(sessionB, "connector-op-1"))
            assertNull(ledger.read(sessionA, "connector-op-missing"))
        }
    }

    @Test fun confirmRejectsWrongPreviewAndKeepsDraft() {
        open().use { db ->
            val ledger = ledger(db)
            ledger.draft(draft(), now)
            val mismatch = ledger.confirm(sessionA, "connector-op-1", "b".repeat(64), now.plusSeconds(10))
            assertEquals(ConnectorConfirm.Rejected(ConnectorRejectReason.PREVIEW_MISMATCH), mismatch)
            assertEquals(ConnectorOperationState.DRAFT, ledger.read(sessionA, "connector-op-1")!!.state)
            assertEquals("draft", db.stateOf("connector-op-1"))
        }
    }

    @Test fun confirmRejectsCrossSessionAndExpiredDrafts() {
        open().use { db ->
            val ledger = ledger(db)
            ledger.draft(draft(), now)
            ledger.draft(draft(operationId = "connector-op-expired", expiresAtMs = now.toEpochMilli()), now)
            assertEquals(
                ConnectorConfirm.Rejected(ConnectorRejectReason.WRONG_SESSION),
                ledger.confirm(sessionB, "connector-op-1", previewSha, now.plusSeconds(10)),
            )
            assertEquals(
                ConnectorConfirm.Rejected(ConnectorRejectReason.EXPIRED),
                ledger.confirm(sessionA, "connector-op-expired", previewSha, now.plusSeconds(10)),
            )
            assertEquals(ConnectorOperationState.DRAFT, ledger.read(sessionA, "connector-op-expired")!!.state)
        }
    }

    @Test fun confirmIsSingleUseAndWritesConfirmedAt() {
        open().use { db ->
            val ledger = confirmed(db)
            assertEquals(ConnectorOperationState.CONFIRMED, ledger.read(sessionA, "connector-op-1")!!.state)
            assertEquals(
                ConnectorConfirm.Rejected(ConnectorRejectReason.NOT_DRAFT),
                ledger.confirm(sessionA, "connector-op-1", previewSha, now.plusSeconds(40)),
            )
            assertEquals("confirmed", db.stateOf("connector-op-1"))
            assertNotEquals("NULL", db.scalar("SELECT confirmed_at FROM connector_operations"))
        }
    }

    @Test fun beginSubmitPersistsSubmittingBeforeExternalCallAndIsVisibleToAnotherLease() {
        open().use { writer ->
            val ledger = confirmed(writer)
            assertTrue(claimed(ledger, "connector-op-1") is ConnectorSubmitClaim.Claimed)
            // A separate read-only lease observes the durable submitting row before any handler runs.
            open().use { reader ->
                assertEquals("submitting", reader.stateOf("connector-op-1"))
                assertEquals(payloadHash, reader.scalar("SELECT request_payload_hash FROM connector_operations"))
            }
        }
    }

    @Test fun beginSubmitRejectsUnconfirmedWrongBindingAndExpiredOperations() {
        open().use { db ->
            val ledger = ledger(db)
            ledger.draft(draft(), now)
            assertEquals(
                ConnectorSubmitClaim.Rejected(ConnectorRejectReason.NOT_CONFIRMED),
                claimed(ledger, "connector-op-1"),
            )
            ledger.confirm(sessionA, "connector-op-1", previewSha, now.plusSeconds(30))
            assertEquals(
                ConnectorSubmitClaim.Rejected(ConnectorRejectReason.BINDING_MISMATCH),
                ledger.beginSubmit(sessionA, "connector-op-1", "e".repeat(64), payloadHash, now.plusSeconds(60)),
            )
            assertEquals(
                ConnectorSubmitClaim.Rejected(ConnectorRejectReason.EXPIRED),
                ledger.beginSubmit(sessionA, "connector-op-1", fingerprint, payloadHash, now.plusSeconds(3_601)),
            )
            assertEquals(ConnectorOperationState.CONFIRMED, ledger.read(sessionA, "connector-op-1")!!.state)
        }
    }

    @Test fun twoConcurrentClaimsYieldExactlyOneClaimedOverRealSqlite() {
        open().use { db -> confirmed(db) }
        val claimed = AtomicInteger()
        val refused = AtomicInteger()
        val start = CountDownLatch(1)
        val threads = (1..2).map { index ->
            Thread({
                open().use { db ->
                    start.await(5, TimeUnit.SECONDS)
                    when (claimed(ledger(db), "connector-op-1")) {
                        is ConnectorSubmitClaim.Claimed -> claimed.incrementAndGet()
                        else -> refused.incrementAndGet()
                    }
                }
            }, "ledger-claim-$index").apply { start() }
        }
        start.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
        threads.forEach { assertTrue("claim thread did not finish", !it.isAlive) }
        assertEquals(1, claimed.get())
        assertEquals(1, refused.get())
        open().use { db -> assertEquals("submitting", db.stateOf("connector-op-1")) }
    }

    @Test fun committedReplayReturnsSameReceiptWithoutSecondExecution() {
        open().use { db ->
            val ledger = confirmed(db)
            assertTrue(claimed(ledger, "connector-op-1") is ConnectorSubmitClaim.Claimed)
            val committed = ConnectorOutcome.Committed("msg-1", JsonValue.obj("success" to JsonValue.bool(true)))
            assertTrue(ledger.resolve(sessionA, "connector-op-1", committed, now.plusSeconds(90)) is ConnectorResolution.Applied)
            assertEquals(ConnectorOperationState.COMMITTED, ledger.read(sessionA, "connector-op-1")!!.state)

            val replay = claimed(ledger, "connector-op-1")
            assertTrue("expected replay only", replay is ConnectorSubmitClaim.AlreadyCommitted)
            assertEquals("msg-1", (replay as ConnectorSubmitClaim.AlreadyCommitted).operation.payload.externalOperationId)

            assertEquals(
                ConnectorSubmitClaim.Rejected(ConnectorRejectReason.BINDING_MISMATCH),
                ledger.beginSubmit(sessionA, "connector-op-1", fingerprint, "8".repeat(64), now.plusSeconds(120)),
            )
        }
    }

    @Test fun submittingIsNotResubmittableAndFailedIsTerminal() {
        open().use { db ->
            val ledger = confirmed(db)
            assertTrue(claimed(ledger, "connector-op-1") is ConnectorSubmitClaim.Claimed)
            assertEquals(
                ConnectorSubmitClaim.Rejected(ConnectorRejectReason.IN_PROGRESS),
                ledger.beginSubmit(sessionA, "connector-op-1", fingerprint, payloadHash, now.plusSeconds(90)),
            )
            val failed = ledger.resolve(sessionA, "connector-op-1", ConnectorOutcome.Failed("provider boom"), now.plusSeconds(100))
            assertTrue(failed is ConnectorResolution.Applied)
            assertEquals(ConnectorOperationState.FAILED, ledger.read(sessionA, "connector-op-1")!!.state)
            assertEquals(
                ConnectorSubmitClaim.Rejected(ConnectorRejectReason.ALREADY_SETTLED),
                ledger.beginSubmit(sessionA, "connector-op-1", fingerprint, payloadHash, now.plusSeconds(120)),
            )
            assertEquals("provider boom", db.scalar("SELECT error FROM connector_operations"))
        }
    }

    @Test fun resolveRejectsCrossSessionAndWrongPredecessor() {
        open().use { db ->
            val ledger = confirmed(db)
            assertEquals(
                ConnectorResolution.Rejected(ConnectorRejectReason.WRONG_SESSION),
                ledger.resolve(sessionB, "connector-op-1", ConnectorOutcome.Failed("x"), now.plusSeconds(10)),
            )
            assertEquals(
                ConnectorResolution.Rejected(ConnectorRejectReason.NOT_SUBMITTING),
                ledger.resolve(sessionA, "connector-op-1", ConnectorOutcome.Failed("x"), now.plusSeconds(10)),
            )
            assertEquals(ConnectorOperationState.CONFIRMED, ledger.read(sessionA, "connector-op-1")!!.state)
        }
    }

    @Test fun outcomeUnknownIsWrittenOnlyFromSubmittingAndOnlyReconcileCanSettle() {
        open().use { db ->
            val ledger = confirmed(db)
            assertEquals(
                ConnectorResolution.Rejected(ConnectorRejectReason.NOT_SUBMITTING),
                ledger.markUnknown(sessionA, "connector-op-1", "before submit"),
            )
            assertTrue(claimed(ledger, "connector-op-1") is ConnectorSubmitClaim.Claimed)
            assertTrue(ledger.markUnknown(sessionA, "connector-op-1", "owner stopped") is ConnectorResolution.Applied)
            assertEquals(ConnectorOperationState.OUTCOME_UNKNOWN, ledger.read(sessionA, "connector-op-1")!!.state)
            assertEquals(
                ConnectorSubmitClaim.Rejected(ConnectorRejectReason.OUTCOME_UNKNOWN),
                ledger.beginSubmit(sessionA, "connector-op-1", fingerprint, payloadHash, now.plusSeconds(90)),
            )
            assertEquals(
                ConnectorResolution.Rejected(ConnectorRejectReason.OUTCOME_UNKNOWN),
                ledger.resolve(sessionA, "connector-op-1", ConnectorOutcome.Failed("guess"), now.plusSeconds(100)),
            )
            val reconciled = ledger.resolve(
                sessionA,
                "connector-op-1",
                ConnectorOutcome.Failed("never_submitted"),
                now.plusSeconds(110),
                reconcileOwner = true,
            )
            assertTrue(reconciled is ConnectorResolution.Applied)
            assertEquals(ConnectorOperationState.FAILED, ledger.read(sessionA, "connector-op-1")!!.state)
        }
    }

    @Test fun reopenKeepsCommittedAndConvergesOrphanSubmittingWithoutReplay() {
        open().use { db -> restartScenario(db) }
        // A new file-open cycle is a process restart: startup recovery runs before any submission.
        open().use { db ->
            assertEquals(1, ledger(db).recoverSubmitting())
            assertEquals(0, ledger(db).recoverSubmitting())
        }
        open().use { db ->
            assertEquals("committed", db.stateOf("connector-op-1"))
            assertEquals("outcome_unknown", db.stateOf("connector-op-orphan"))
            // The unrelated draft is untouched, and every session keeps its own rows.
            assertEquals("draft", db.stateOf("connector-draft-b"))
            assertEquals(0L, db.scalarLong("SELECT count(*) FROM connector_operations WHERE state='submitting'"))
            assertEquals(
                ConnectorSubmitClaim.Rejected(ConnectorRejectReason.OUTCOME_UNKNOWN),
                ledger(db).beginSubmit(sessionA, "connector-op-orphan", fingerprint, payloadHash, now.plusSeconds(3_000)),
            )
        }
    }

    @Test fun draftPersistsFrozenPreviewBytesAndDigestVerbatim() {
        open().use { db ->
            val ledger = ledger(db)
            val operation = ledger.draft(frozenDraft(), now)
            assertEquals(ConnectorOperationState.DRAFT, operation.state)
            assertEquals(frozenPreviewSha, operation.payload.previewSha256)
            assertEquals(frozenIdempotency, operation.payload.idempotencyKey)

            // The stored bytes and digest are exactly the frozen serialization, not a sorted one.
            val predicate = "WHERE operation_id='$frozenOperationId'"
            assertEquals(frozenPreviewBytes, db.scalar("SELECT preview_json FROM connector_operations $predicate"))
            assertEquals(frozenPreviewSha, db.scalar("SELECT preview_sha256 FROM connector_operations $predicate"))
            assertEquals(frozenIdempotency, db.scalar("SELECT idempotency_key FROM connector_operations $predicate"))
            assertNotEquals(frozenCanonicalSha, frozenPreviewSha)

            // The read record keeps the same bytes and exposes the parsed object only as a view.
            val read = ledger.read(sessionA, frozenOperationId)!!
            assertEquals(frozenPreviewBytes, read.payload.preview!!.serialized)
            assertEquals(JsonValue.parse(frozenPreviewBytes), read.payload.preview!!.value)
            assertEquals(frozenPreviewSha, read.payload.previewSha256)

            // Confirmation binds to the frozen digest; a re-canonicalized digest must not confirm.
            assertEquals(
                ConnectorConfirm.Rejected(ConnectorRejectReason.PREVIEW_MISMATCH),
                ledger.confirm(sessionA, frozenOperationId, frozenCanonicalSha, now.plusSeconds(10)),
            )
            assertTrue(ledger.confirm(sessionA, frozenOperationId, frozenPreviewSha, now.plusSeconds(20)) is ConnectorConfirm.Confirmed)
        }
    }

    @Test fun frozenPreviewBytesSurviveReopenUnchanged() {
        open().use { db -> ledger(db).draft(frozenDraft(), now) }
        open().use { db ->
            val predicate = "WHERE operation_id='$frozenOperationId'"
            assertEquals(frozenPreviewBytes, db.scalar("SELECT preview_json FROM connector_operations $predicate"))
            assertEquals(frozenPreviewSha, db.scalar("SELECT preview_sha256 FROM connector_operations $predicate"))
            assertEquals(frozenPreviewBytes, ledger(db).read(sessionA, frozenOperationId)!!.payload.preview!!.serialized)
        }
    }

    @Test fun readingLegacyRowKeepsStoredDigestAndDoesNotReorderPreview() {
        val legacyBytes =
            """{"action":"send","provider_id":"google-work","capability":"mail","acl":{"scope":"private"},""" +
                """"recipients":["a@example.test"]}"""
        val legacySha = "0123456789abcdef".repeat(4)
        open().use { db ->
            db.transaction {
                execute(
                    "INSERT INTO connector_operations(operation_id,session_id,provider_id,capability,action," +
                        "preview_sha256,idempotency_key,state,preview_json,created_at) VALUES (?,?,?,?,?,?,?,'draft',?,?)",
                    listOf(
                        SqlValue.Text("legacy-op"),
                        SqlValue.Text(sessionA),
                        SqlValue.Text(provider),
                        SqlValue.Text(capability),
                        SqlValue.Text(action),
                        SqlValue.Text(legacySha),
                        SqlValue.Text("legacy-idempotency"),
                        SqlValue.Text(legacyBytes),
                        SqlValue.Text("2026-11-30T04:00:00+00:00"),
                    ),
                )
            }
        }
        open().use { db ->
            val ledger = ledger(db)
            val read = ledger.read(sessionA, "legacy-op")!!
            // The stored digest is authoritative; read never recomputes or rewrites it.
            assertEquals(legacySha, read.payload.previewSha256)
            assertEquals(legacyBytes, read.payload.preview!!.serialized)
            assertNotEquals(legacySha, read.payload.preview!!.sha256)
            assertTrue(ledger.confirm(sessionA, "legacy-op", legacySha, now.plusSeconds(10)) is ConnectorConfirm.Confirmed)
            assertEquals(legacySha, db.scalar("SELECT preview_sha256 FROM connector_operations WHERE operation_id='legacy-op'"))
            assertEquals(legacyBytes, db.scalar("SELECT preview_json FROM connector_operations WHERE operation_id='legacy-op'"))
        }
    }

    /** Builds the restart scenario: one committed row and one orphan submitting row. */
    private fun restartScenario(db: SqlDatabase) {
        val ledger = confirmed(db)
        assertTrue(claimed(ledger, "connector-op-1") is ConnectorSubmitClaim.Claimed)
        ledger.resolve(sessionA, "connector-op-1", ConnectorOutcome.Committed("msg-1", JsonValue.obj()), now.plusSeconds(90))

        val orphan = confirmed(db, "connector-op-orphan")
        assertTrue(claimed(orphan, "connector-op-orphan") is ConnectorSubmitClaim.Claimed)
        ledger.draft(draft(operationId = "connector-draft-b", session = sessionB), now)
    }
}
