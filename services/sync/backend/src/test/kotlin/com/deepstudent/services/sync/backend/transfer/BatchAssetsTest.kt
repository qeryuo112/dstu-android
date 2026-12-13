package com.deepstudent.services.sync.backend.transfer

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.sync.api.DomainSyncAdapter
import com.deepstudent.services.sync.api.SyncChangeReceipt
import com.deepstudent.services.sync.api.SyncError
import com.deepstudent.services.sync.backend.ObjectProvider
import com.deepstudent.services.sync.backend.SyncBatch
import com.deepstudent.services.sync.backend.SyncBatchCodec
import com.deepstudent.services.sync.backend.SyncFailure
import com.deepstudent.services.sync.backend.SyncWireCodec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class BatchAssetsTest {
    @Test fun downloadInstallsVerifiedChatAssetBeforeApplyingItsRow() = runBlocking {
        val activeRoot = Files.createTempDirectory("s328-chat-asset-receive").toFile()
        try {
            val attachmentId = "att_s328"
            val messageId = "msg_s328"
            val asset = "desktop attachment exact bytes".toByteArray()
            val hash = Digests.toHex(java.security.MessageDigest.getInstance("SHA-256").digest(asset))
            val storagePath = "active/chat_attachments/$attachmentId/$hash"
            val manifestKey = "data_governance/file_manifests/assets/desktop.json"
            val objectKey = "data_governance/asset_objects/$hash"
            val provider = MemoryObjectProvider().apply {
                objects[manifestKey] = """
                    {"entries":{"$storagePath":{"sha256":"$hash","size":${asset.size},"updated_at":"2026-12-12T00:00:00Z","revision":1,"object_key":"$objectKey","device_id":"desktop"}},"updated_at":"2026-12-12T00:00:00Z"}
                """.trimIndent().toByteArray()
                objects[objectKey] = asset
                objects[SyncWireCodec.changeKey("desktop", 1u, 1u, "op", false)] = SyncBatchCodec.encode(
                    SyncBatch(
                        listOf(
                            JsonValue.parseObject(
                                """{"table_name":"chat_v2_attachments","record_id":"$attachmentId","operation":"Insert","data":{"id":"$attachmentId","message_id":"$messageId","status":"ready","storage_path":"$storagePath","content_hash":"$hash","size":${asset.size},"deleted_at":null},"changed_at":"2026-12-12T00:00:00Z","change_log_id":1,"database_name":"chat_v2"}""",
                            ),
                        ),
                        "desktop",
                        3u,
                        1u,
                        "desktop",
                        null,
                    ),
                )
            }
            val adapter = object : DomainSyncAdapter {
                override fun pending(): List<ByteArray> = emptyList()
                override fun markPublished(changeLogIds: List<Long>, version: Long) = Unit
                override fun cursor(device: String): Long = 0
                override fun apply(device: String, seq: Long, changes: List<ByteArray>) {
                    val localAsset = activeRoot.toPath().resolve("chat_attachments/$attachmentId/$hash")
                    assertTrue("ready chat row was applied before its attachment bytes existed", Files.isRegularFile(localAsset))
                    assertArrayEquals(asset, Files.readAllBytes(localAsset))
                }
            }
            val state = object : SyncUploadState {
                override fun published(): Long = 0
                override fun markPublished(seq: Long) = Unit
            }
            val compression = object : SyncCompression {
                override fun encode(bytes: ByteArray): ByteArray = bytes
                override fun decode(bytes: ByteArray): ByteArray = bytes
            }
            val assets = object : BatchAssets {
                override suspend fun beforeApply(changes: List<JsonValue.Object>, correlationId: String) {
                    assertTrue(correlationId == "s328-correlation")
                    assertTrue(changes.any { (it["table_name"] as? JsonValue.Text)?.value == "chat_v2_attachments" })
                    val target = activeRoot.toPath().resolve("chat_attachments/$attachmentId/$hash")
                    Files.createDirectories(target.parent)
                    Files.write(target, asset)
                }
                override suspend fun beforePublish(changes: List<JsonValue.Object>, correlationId: String) = Unit
            }
            ChangeTransfer(
                provider,
                compression,
                state,
                adapter,
                "android",
                publication = PublicationOptions(batchAssets = assets),
            ).download("s328-correlation")
        } finally {
            activeRoot.deleteRecursively()
        }
    }

    private class MemoryObjectProvider : ObjectProvider {
        val objects = mutableMapOf<String, ByteArray>()
        val events = mutableListOf<String>()
        val putPayloads = mutableListOf<ByteArray>()
        var failNextPut = false

        override suspend fun get(key: String): ByteArray? {
            events += "get:$key"
            return objects[key]?.copyOf()
        }

        override suspend fun put(key: String, value: ByteArray, ifAbsent: Boolean) {
            if (failNextPut) {
                failNextPut = false
                throw SyncFailure(SyncError.NETWORK)
            }
            if (ifAbsent && key in objects) throw SyncFailure(SyncError.ALREADY_EXISTS)
            events += "put:$key"
            putPayloads += value.copyOf()
            objects[key] = value.copyOf()
        }

        override suspend fun list(prefix: String): List<String> = objects.keys.filter { it.startsWith(prefix) }

        override suspend fun delete(key: String) {
            objects.remove(key)
        }
    }

    @Test fun uploadChecksBatchAssetsAfterNormalizationAndBeforeWirePublishAndAck() = runBlocking {
        val provider = MemoryObjectProvider()
        val events = provider.events
        val change = JsonValue.Object.Builder().put("table_name", "notes").put("record_id", "n1")
            .put("operation", "Insert").put("data", JsonValue.Object.EMPTY).put("changed_at", "t")
            .put("change_log_id", 9).put("database_name", "vfs").build().literal().toByteArray()
        val adapter = object : DomainSyncAdapter {
            override fun pending(): List<ByteArray> = listOf(change)
            override fun markPublished(changeLogIds: List<Long>, version: Long) {
                events += "adapter-ack"
            }
            override fun cursor(device: String): Long = 0
            override fun apply(device: String, seq: Long, changes: List<ByteArray>) = Unit
        }
        val state = object : SyncUploadState {
            override fun published(): Long = 0
            override fun markPublished(seq: Long) {
                events += "state-ack"
            }
        }
        val assets = object : BatchAssets {
            override suspend fun beforeApply(changes: List<JsonValue.Object>, correlationId: String) = Unit
            override suspend fun beforePublish(changes: List<JsonValue.Object>, correlationId: String) {
                assertEquals("notes", (changes.single()["table_name"] as JsonValue.Text).value)
                events += "asset-check"
            }
        }
        val compression = object : SyncCompression {
            override fun encode(bytes: ByteArray): ByteArray = bytes
            override fun decode(bytes: ByteArray): ByteArray = bytes
        }

        ChangeTransfer(
            provider,
            compression,
            state,
            adapter,
            "sender",
            publication = PublicationOptions(batchAssets = assets),
        ).upload(3, "s328-publish")

        val wireWrite = events.indexOfFirst { it.startsWith("put:data_governance/changes/") }
        assertTrue(events.indexOf("asset-check") >= 0)
        assertTrue(events.indexOf("asset-check") < wireWrite)
        assertTrue(wireWrite < events.indexOf("adapter-ack"))
        assertTrue(events.indexOf("adapter-ack") < events.indexOf("state-ack"))
    }

    @Test fun seedAssetFailurePrecedesReservationAndPendingReplayChecksTheSameReservedBytes() = runBlocking {
        val provider = MemoryObjectProvider().apply { failNextPut = true }
        val journal = TestPublicationJournal()
        val domain = EmptyDomainAdapter()
        val seedRows = listOf(
            JsonValue.parseObject(
                """{"table_name":"notes","record_id":"seed-note","operation":"Insert","data":{},"changed_at":"s328-seed","database_name":"vfs"}""",
            ),
        )
        val checkedBatches = mutableListOf<List<String>>()
        var rejectFirstCheck = true
        val assets = object : BatchAssets {
            override suspend fun beforeApply(changes: List<JsonValue.Object>, correlationId: String) = Unit
            override suspend fun beforePublish(changes: List<JsonValue.Object>, correlationId: String) {
                assertEquals("s328-seed-replay", correlationId)
                assertEquals("seed-note", (changes.single()["record_id"] as JsonValue.Text).value)
                checkedBatches += changes.map(JsonValue.Object::literal)
                if (rejectFirstCheck) {
                    rejectFirstCheck = false
                    throw SyncFailure(SyncError.STORAGE)
                }
            }
        }
        val transfer = ChangeTransfer(
            provider,
            IdentityCompression,
            journal,
            domain,
            "seed-device",
            publication = PublicationOptions(
                seed = RepositorySeed { SeedPublication(seedRows.map { it.literal().toByteArray() }, emptyList()) },
                batchAssets = assets,
            ),
        )

        val unprepared = assertThrows(SyncFailure::class.java) {
            runBlocking { transfer.upload(4, "s328-seed-replay") }
        }
        assertEquals(SyncError.STORAGE, unprepared.error)
        assertEquals(0, journal.reserveCount)
        assertEquals(null, journal.pending())
        assertTrue(provider.putPayloads.isEmpty())

        val interrupted = assertThrows(SyncFailure::class.java) {
            runBlocking { transfer.upload(4, "s328-seed-replay") }
        }
        assertEquals(SyncError.NETWORK, interrupted.error)
        val reserved = requireNotNull(journal.pending())
        val reservedBytes = reserved.payload.copyOf()
        assertTrue(reserved.seed)
        assertEquals(1, journal.reserveCount)
        assertEquals(0, journal.published())
        assertTrue(provider.putPayloads.isEmpty())

        transfer.resumePending("s328-seed-replay")

        assertEquals(1, journal.reserveCount)
        assertEquals(1L, journal.published())
        assertEquals(null, journal.pending())
        assertEquals(
            listOf(
                seedRows.map(JsonValue.Object::literal),
                seedRows.map(JsonValue.Object::literal),
                seedRows.map(JsonValue.Object::literal),
            ),
            checkedBatches,
        )
        assertArrayEquals(reservedBytes, provider.putPayloads.single())
        assertArrayEquals(reservedBytes, provider.objects.getValue(reserved.key))
    }

    @Test fun uploadFiltersEarlierNullRowsCoveredBySameBatchDeletesAndReplaysAllReceipts() {
        val emptyInsertOne = change("chat_v2", "empty-session", "Insert", JsonValue.Null, 1)
        val liveRowOne = change("chat_v2", "live-session", "Insert", data("live-one"), 2)
        val emptyInsertTwo = change("chat_v2_blocks", "empty-block-one", "Insert", JsonValue.Null, 3)
        val emptyUpdate = change("chat_v2_blocks", "empty-block-two", "Update", JsonValue.Null, 4)
        val liveRowTwo = change("chat_v2_blocks", "live-block", "Update", data("live-two"), 5)
        val emptyInsertThree = change("chat_v2_blocks", "empty-block-two", "Insert", JsonValue.Null, 6)
        val deleteOne = change("chat_v2", "empty-session", "Delete", JsonValue.Null, 7)
        val deleteTwo = change("chat_v2_blocks", "empty-block-one", "Delete", JsonValue.Null, 8)
        val deleteThree = change("chat_v2_blocks", "empty-block-two", "Delete", JsonValue.Null, 9)
        val changes = listOf(
            emptyInsertOne,
            liveRowOne,
            emptyInsertTwo,
            emptyUpdate,
            liveRowTwo,
            emptyInsertThree,
            deleteOne,
            deleteTwo,
            deleteThree,
        )
        val expected = listOf(liveRowOne, liveRowTwo, deleteOne, deleteTwo, deleteThree)
        val checkedBatches = mutableListOf<List<JsonValue.Object>>()
        val assets = object : BatchAssets {
            override suspend fun beforeApply(changes: List<JsonValue.Object>, correlationId: String) = Unit
            override suspend fun beforePublish(changes: List<JsonValue.Object>, correlationId: String) {
                checkedBatches += changes.toList()
            }
        }
        val provider = MemoryObjectProvider().apply { failNextPut = true }
        val journal = TestPublicationJournal()
        val acknowledged = mutableListOf<List<SyncChangeReceipt>>()
        val transfer = uploadTransfer(changes, provider, journal, assets) { acknowledged += it.toList() }
        val receipts = (1L..changes.size.toLong()).map { SyncChangeReceipt("chat_v2", it) }

        val failed = assertThrows(SyncFailure::class.java) {
            runBlocking { transfer.upload(3, "s328-incremental-retry") }
        }

        assertEquals(SyncError.NETWORK, failed.error)
        assertTrue(acknowledged.isEmpty())
        assertTrue(provider.putPayloads.isEmpty())
        val reserved = requireNotNull(journal.pending())
        val reservedBytes = reserved.payload.copyOf()
        assertEquals(receipts, reserved.receipts)
        assertEquals(expected, SyncBatchCodec.decode(reserved.payload).changes)

        runBlocking { transfer.resumePending("s328-incremental-retry") }

        assertEquals(listOf(expected, expected), checkedBatches)
        assertEquals(expected, SyncBatchCodec.decode(provider.putPayloads.single()).changes)
        assertArrayEquals(reservedBytes, provider.putPayloads.single())
        assertArrayEquals(reservedBytes, provider.objects.getValue(reserved.key))
        assertEquals(listOf(receipts), acknowledged)
        assertEquals(1, journal.reserveCount)
        assertEquals(1L, journal.published())
        assertEquals(null, journal.pending())
    }

    @Test fun uploadKeepsRowsWithDifferentKeysOrNonDeleteFinalOperations() = runBlocking {
        val crossDatabaseRow = change("chat_v2", "shared-id", "Insert", JsonValue.Null, 1)
        val sameIdOtherDatabase = change("chat_v2", "shared-id", "Insert", JsonValue.Null, 2, database = "mistakes")
        val otherDatabaseDelete = change("chat_v2", "shared-id", "Delete", JsonValue.Null, 3, database = "mistakes")
        val otherTableRow = change("chat_v2", "shared-table-id", "Insert", JsonValue.Null, 4)
        val sameDatabaseOtherTable = change("chat_v2_blocks", "shared-table-id", "Insert", JsonValue.Null, 5)
        val otherTableDelete = change("chat_v2_blocks", "shared-table-id", "Delete", JsonValue.Null, 6)
        val independentNullRow = change("chat_v2_blocks", "independent", "Update", JsonValue.Null, 7)
        val deleteBeforeInsert = change("chat_v2", "recreated", "Delete", JsonValue.Null, 8)
        val insertAfterDelete = change("chat_v2", "recreated", "Insert", JsonValue.Null, 9)
        val nonEmptyInsert = change("chat_v2", "non-empty-insert", "Insert", data("insert"), 10)
        val deleteAfterInsert = change("chat_v2", "non-empty-insert", "Delete", JsonValue.Null, 11)
        val nonEmptyUpdate = change("chat_v2_blocks", "non-empty-update", "Update", data("update"), 12)
        val deleteAfterUpdate = change("chat_v2_blocks", "non-empty-update", "Delete", JsonValue.Null, 13)
        val implicitVfsRow = JsonValue.parseObject(
            """{"table_name":"notes","record_id":"implicit-vfs","operation":"Insert","data":null,"changed_at":"s328-incremental","change_log_id":14}""",
        )
        val explicitVfsDelete = change("notes", "implicit-vfs", "Delete", JsonValue.Null, 15, database = "vfs")
        val changes = listOf(
            crossDatabaseRow,
            sameIdOtherDatabase,
            otherDatabaseDelete,
            otherTableRow,
            sameDatabaseOtherTable,
            otherTableDelete,
            independentNullRow,
            deleteBeforeInsert,
            insertAfterDelete,
            nonEmptyInsert,
            deleteAfterInsert,
            nonEmptyUpdate,
            deleteAfterUpdate,
            implicitVfsRow,
            explicitVfsDelete,
        )
        val expected = listOf(
            crossDatabaseRow,
            otherDatabaseDelete,
            otherTableRow,
            otherTableDelete,
            independentNullRow,
            deleteBeforeInsert,
            insertAfterDelete,
            nonEmptyInsert,
            deleteAfterInsert,
            nonEmptyUpdate,
            deleteAfterUpdate,
            explicitVfsDelete,
        )
        val provider = MemoryObjectProvider()
        val journal = TestPublicationJournal()
        val transfer = uploadTransfer(changes, provider, journal)

        transfer.upload(3, "s328-incremental-keys")

        assertEquals(expected, SyncBatchCodec.decode(provider.putPayloads.single()).changes)
    }

    @Test fun duplicateReceiptOnCoveredRowRejectsBeforeReservationOrPublish() {
        val coveredNullRow = change("chat_v2", "covered", "Insert", JsonValue.Null, 1)
        val duplicateReceiptRow = change("chat_v2_blocks", "active", "Insert", data("active"), 1)
        val delete = change("chat_v2", "covered", "Delete", JsonValue.Null, 2)
        val assetsCalled = mutableListOf<List<JsonValue.Object>>()
        val assets = object : BatchAssets {
            override suspend fun beforeApply(changes: List<JsonValue.Object>, correlationId: String) = Unit
            override suspend fun beforePublish(changes: List<JsonValue.Object>, correlationId: String) {
                assetsCalled += changes
            }
        }
        val provider = MemoryObjectProvider()
        val journal = TestPublicationJournal()
        val acknowledged = mutableListOf<List<SyncChangeReceipt>>()
        val transfer = uploadTransfer(listOf(coveredNullRow, duplicateReceiptRow, delete), provider, journal, assets) {
            acknowledged += it
        }

        val failure = assertThrows(SyncFailure::class.java) {
            runBlocking { transfer.upload(3, "s328-incremental-duplicate") }
        }

        assertEquals(SyncError.INVALID_REPOSITORY, failure.error)
        assertTrue(assetsCalled.isEmpty())
        assertTrue(provider.putPayloads.isEmpty())
        assertTrue(acknowledged.isEmpty())
        assertEquals(0, journal.reserveCount)
        assertEquals(null, journal.pending())
    }

    private fun change(
        table: String,
        recordId: String,
        operation: String,
        data: JsonValue,
        changeLogId: Long,
        database: String = "chat_v2",
    ): JsonValue.Object = JsonValue.Object.Builder()
        .put("table_name", table)
        .put("record_id", recordId)
        .put("operation", operation)
        .put("data", data)
        .put("changed_at", "s328-incremental")
        .put("change_log_id", changeLogId)
        .put("database_name", database)
        .build()

    private fun data(value: String): JsonValue.Object = JsonValue.Object.Builder().put("value", value).build()

    private fun uploadTransfer(
        changes: List<JsonValue.Object>,
        provider: MemoryObjectProvider,
        state: PublicationJournal,
        batchAssets: BatchAssets = NoBatchAssets,
        onPublishedReceipts: (List<SyncChangeReceipt>) -> Unit = {},
    ): ChangeTransfer {
        val adapter = object : DomainSyncAdapter {
            override fun pending(): List<ByteArray> = changes.map { it.literal().toByteArray() }
            override fun markPublished(changeLogIds: List<Long>, version: Long) = Unit
            override fun markPublishedReceipts(receipts: List<SyncChangeReceipt>, version: Long) = onPublishedReceipts(receipts)
            override fun cursor(device: String): Long = 0
            override fun apply(device: String, seq: Long, changes: List<ByteArray>) = Unit
        }
        return ChangeTransfer(
            provider,
            IdentityCompression,
            state,
            adapter,
            "sender",
            publication = PublicationOptions(batchAssets = batchAssets),
        )
    }

    private object IdentityCompression : SyncCompression {
        override fun encode(bytes: ByteArray): ByteArray = bytes
        override fun decode(bytes: ByteArray): ByteArray = bytes
    }

    private class EmptyDomainAdapter : DomainSyncAdapter {
        override fun pending(): List<ByteArray> = emptyList()
        override fun markPublished(changeLogIds: List<Long>, version: Long) = Unit
        override fun cursor(device: String): Long = 0
        override fun apply(device: String, seq: Long, changes: List<ByteArray>) = Unit
    }

    private class TestPublicationJournal : PublicationJournal {
        private var sequence = 0L
        private var reservation: PendingPublication? = null
        var reserveCount = 0
            private set

        override fun published(): Long = sequence
        override fun markPublished(seq: Long) {
            sequence = seq
        }
        override fun pending(): PendingPublication? = reservation
        override fun reserve(publication: PendingPublication) {
            reserveCount++
            reservation = publication
        }
        override fun complete(publication: PendingPublication) {
            require(reservation === publication)
            sequence = publication.sequence
            reservation = null
        }
    }
}
