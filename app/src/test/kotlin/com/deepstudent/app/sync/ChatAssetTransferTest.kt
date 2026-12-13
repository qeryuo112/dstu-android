package com.deepstudent.app.sync

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.resources.api.ChatAttachmentId
import com.deepstudent.services.resources.api.ChatAttachmentPath
import com.deepstudent.services.resources.backend.assets.AssetManifestCodec
import com.deepstudent.services.sync.api.DomainSyncAdapter
import com.deepstudent.services.sync.backend.ObjectProvider
import com.deepstudent.services.sync.backend.PlainSyncPayload
import com.deepstudent.services.sync.backend.SyncBatch
import com.deepstudent.services.sync.backend.SyncBatchCodec
import com.deepstudent.services.sync.backend.SyncFailure
import com.deepstudent.services.sync.backend.SyncWireCodec
import com.deepstudent.services.sync.backend.transfer.ChangeTransfer
import com.deepstudent.services.sync.backend.transfer.PublicationOptions
import com.deepstudent.services.sync.backend.transfer.SyncCompression
import com.deepstudent.services.sync.backend.transfer.SyncUploadState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ChatAssetTransferTest {
    private val root = Files.createTempDirectory("s328-chat-sync").toFile()
    private val activeRoot = File(root, "active").apply { mkdirs() }
    private val attachmentId = "att_s328"
    private val messageId = "msg_s328"
    private val bytes = "desktop attachment exact bytes".toByteArray()
    private val hash = Digests.sha256Hex(bytes)
    private val path = ChatAttachmentPath.build(ChatAttachmentId.parse(attachmentId), hash)
    private val manifestKey = "data_governance/file_manifests/assets/desktop.json"
    private val objectKey = "data_governance/asset_objects/$hash"
    private val row = JsonValue.parseObject(
        """{"table_name":"chat_v2_attachments","record_id":"$attachmentId","operation":"Insert","data":{"id":"$attachmentId","message_id":"$messageId","status":"ready","storage_path":"${path.value}","content_hash":"$hash","size":${bytes.size},"deleted_at":null},"changed_at":"2026-12-12T00:00:00Z","change_log_id":1,"database_name":"chat_v2"}""",
    )

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun downloadsExactAssetBeforeApplyingReadyAttachmentAndRepeatedReceiveIsIdempotent() = runBlocking {
        val provider = MemoryObjectProvider().apply { addRemoteAsset(this) }
        provider.put(
            SyncWireCodec.changeKey("desktop", 1u, 1u, "op", false),
            SyncBatchCodec.encode(SyncBatch(listOf(row), "desktop", 3u, 1u, "desktop", null)),
        )
        val adapter = CapturingAdapter { applied ->
            val file = File(activeRoot, "chat_attachments/$attachmentId/$hash")
            assertTrue("ready attachment row applied before durable asset installation", file.isFile)
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(attachmentId, applied.single().recordId())
        }
        val transfer = ChangeTransfer(
            provider,
            Compression,
            State(),
            adapter,
            "android",
            publication = PublicationOptions(
                batchAssets = ChatAssetTransfer(
                    provider,
                    PlainSyncPayload,
                    "android",
                    activeRoot,
                ),
            ),
        )
        transfer.download("s328-inbound")
        transfer.download("s328-inbound-again")
        assertEquals(1, adapter.applied)
        assertArrayEquals(bytes, File(activeRoot, "chat_attachments/$attachmentId/$hash").readBytes())
    }

    @Test fun publishesContentAddressedObjectBeforeSingleManifestAndReusesItOnRepeat() = runBlocking {
        val otherManifest = "data_governance/file_manifests/blobs/untouched.json"
        val otherManifestBytes = byteArrayOf(4, 2, 9)
        val provider = MemoryObjectProvider().apply { objects[otherManifest] = otherManifestBytes.copyOf() }
        val storePath = File(activeRoot, "chat_attachments/$attachmentId/$hash")
        storePath.parentFile!!.mkdirs()
        storePath.writeBytes(bytes)
        val assets = ChatAssetTransfer(provider, PlainSyncPayload, "android-device", activeRoot)
        assets.beforePublish(listOf(row), "s328-publish")
        assets.beforePublish(listOf(row), "s328-publish-again")
        val manifestKeys = provider.objects.keys.filter { it.startsWith("data_governance/file_manifests/assets/") }
        assertEquals(1, manifestKeys.size)
        val objectWrites = provider.events.filter { it.startsWith("put:$objectKey") }
        assertEquals(1, objectWrites.size)
        assertTrue(provider.events.indexOf(objectWrites.single()) < provider.events.indexOf("put:${manifestKeys.single()}"))
        assertArrayEquals(bytes, provider.objects.getValue(objectKey))
        val manifest = AssetManifestCodec.decode(provider.objects.getValue(manifestKeys.single()))
        val entry = manifest.entries.getValue(path.value)
        assertEquals(hash, entry.sha256)
        assertEquals(bytes.size.toULong(), entry.size)
        assertEquals(objectKey, entry.objectKey)
        assertArrayEquals(otherManifestBytes, provider.objects.getValue(otherManifest))
    }

    @Test fun rejectsAttachmentIdHashSizeAndPathMismatchBeforeAnyApplyOrUpload() = runBlocking {
        val malformed = JsonValue.parseObject(row.literal().replace("\"record_id\":\"$attachmentId\"", "\"record_id\":\"att_other\""))
        val provider = MemoryObjectProvider().apply {
            put(
                SyncWireCodec.changeKey("desktop", 1u, 1u, "op", false),
                SyncBatchCodec.encode(SyncBatch(listOf(malformed), "desktop", 3u, 1u, "desktop", null)),
            )
        }
        val adapter = CapturingAdapter { error("invalid attachment row reached apply") }
        val failure = assertThrows(SyncFailure::class.java) {
            runBlocking {
                ChangeTransfer(
                    provider,
                    Compression,
                    State(),
                    adapter,
                    "android",
                    publication = PublicationOptions(
                        batchAssets = ChatAssetTransfer(
                            provider,
                            PlainSyncPayload,
                            "android",
                            activeRoot,
                        ),
                    ),
                ).download("s328-invalid")
            }
        }
        assertTrue(failure.error.name in setOf("INVALID_REPOSITORY", "STORAGE"))
        assertEquals(0, adapter.applied)
    }

    private fun addRemoteAsset(provider: MemoryObjectProvider) {
        provider.objects[manifestKey] = """
            {"entries":{"${path.value}":{"sha256":"$hash","size":${bytes.size},"updated_at":"2026-12-12T00:00:00Z","revision":1,"object_key":"$objectKey","device_id":"desktop"}},"updated_at":"2026-12-12T00:00:00Z"}
        """.trimIndent().toByteArray()
        provider.objects[objectKey] = bytes.copyOf()
    }

    private fun JsonValue.Object.recordId(): String = (this["record_id"] as JsonValue.Text).value

    private class MemoryObjectProvider : ObjectProvider {
        val objects = linkedMapOf<String, ByteArray>()
        val events = mutableListOf<String>()
        val listedKeys = linkedSetOf<String>()

        override suspend fun get(key: String): ByteArray? {
            events += "get:$key"
            return objects[key]?.copyOf()
        }

        override suspend fun put(key: String, value: ByteArray, ifAbsent: Boolean) {
            if (ifAbsent && key in objects) throw SyncFailure(com.deepstudent.services.sync.api.SyncError.ALREADY_EXISTS)
            events += "put:$key"
            objects[key] = value.copyOf()
        }

        override suspend fun list(prefix: String): List<String> {
            events += "list:$prefix"
            return (objects.keys + listedKeys).filter { it.startsWith(prefix) }.sorted()
        }

        override suspend fun delete(key: String) {
            objects.remove(key)
        }
    }

    private class CapturingAdapter(private val beforeApply: (List<JsonValue.Object>) -> Unit) : DomainSyncAdapter {
        var applied = 0
        private var cursor = 0L

        override fun pending(): List<ByteArray> = emptyList()
        override fun markPublished(changeLogIds: List<Long>, version: Long) = Unit
        override fun cursor(device: String): Long = cursor
        override fun apply(device: String, seq: Long, changes: List<ByteArray>) {
            applied++
            cursor = seq
            beforeApply(changes.map { JsonValue.parseObject(it.decodeToString()) })
        }
    }

    private class State : SyncUploadState {
        override fun published(): Long = 0
        override fun markPublished(seq: Long) = Unit
    }

    private object Compression : SyncCompression {
        override fun encode(bytes: ByteArray): ByteArray = bytes
        override fun decode(bytes: ByteArray): ByteArray = bytes
    }

    @Test fun rejectsCorruptedRemoteObjectAndTombstonedEntryWithoutApplyingRow() = runBlocking {
        val corruptedProvider = MemoryObjectProvider().apply {
            addRemoteAsset(this)
            objects[objectKey] = bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            putBatch(this, row)
        }
        val corruptAdapter = CapturingAdapter { error("corrupted attachment row reached apply") }
        val corrupted = assertThrows(SyncFailure::class.java) {
            runBlocking { incoming(corruptedProvider, corruptAdapter).download("s328-corrupt") }
        }
        assertEquals("INVALID_REPOSITORY", corrupted.error.name)
        assertEquals(0, corruptAdapter.applied)
        assertTrue(!File(activeRoot, "chat_attachments/$attachmentId/$hash").exists())

        val deletedAt = "2026-12-13T00:00:00Z"
        val tombstonedProvider = MemoryObjectProvider().apply {
            addRemoteAsset(this)
            objects["data_governance/tombstones/assets.json"] = """
                {"entries":{"${path.value}":{"deleted_at":"$deletedAt","device_id":"desktop","size":${bytes.size}}},"updated_at":"$deletedAt"}
            """.trimIndent().toByteArray()
            putBatch(this, row)
        }
        val tombstoneAdapter = CapturingAdapter { error("tombstoned attachment row reached apply") }
        val tombstoned = assertThrows(SyncFailure::class.java) {
            runBlocking { incoming(tombstonedProvider, tombstoneAdapter).download("s328-tombstone") }
        }
        assertEquals("INVALID_REPOSITORY", tombstoned.error.name)
        assertEquals(0, tombstoneAdapter.applied)
        assertTrue(!File(activeRoot, "chat_attachments/$attachmentId/$hash").exists())
    }

    @Test fun unrelatedAndLegacyRowsDoNotTriggerAssetRequestsAndOversizedRowsFailClosed() = runBlocking {
        val provider = MemoryObjectProvider()
        val assets = ChatAssetTransfer(provider, PlainSyncPayload, "android-device", activeRoot)
        val note = JsonValue.parseObject(
            """{"table_name":"notes","record_id":"n1","operation":"Insert","data":{},"changed_at":"t"}""",
        )
        val legacy = JsonValue.parseObject(
            """{"table_name":"chat_v2_attachments","record_id":"legacy","operation":"Insert","data":{"id":"legacy","message_id":"m1","status":"ready","storage_path":null,"content_hash":"$hash","size":${bytes.size}},"changed_at":"t"}""",
        )
        assets.beforePublish(listOf(note, legacy), "s328-unrelated")
        assets.beforeApply(listOf(note, legacy), "s328-unrelated")
        assertTrue(provider.events.isEmpty())

        val oversized = JsonValue.parseObject(row.literal().replace("\"size\":${bytes.size}", "\"size\":16777217"))
        val failure = assertThrows(SyncFailure::class.java) {
            runBlocking { assets.beforePublish(listOf(oversized), "s328-oversized") }
        }
        assertEquals("LIMIT_EXCEEDED", failure.error.name)
        assertTrue(provider.events.isEmpty())
    }

    @Test fun encryptedAssetUsesCiphertextAddressAndManifestCodecFields() = runBlocking {
        val provider = MemoryObjectProvider()
        val local = File(activeRoot, "chat_attachments/$attachmentId/$hash")
        local.parentFile!!.mkdirs()
        local.writeBytes(bytes)
        val encrypted = FakeEncryptedCodec()
        val assets = ChatAssetTransfer(provider, encrypted, "android-device", activeRoot)
        assets.beforePublish(listOf(row), "s328-encrypted-upload")
        assets.beforePublish(listOf(row), "s328-encrypted-upload-replay")
        val manifestKey = provider.objects.keys.single { it.startsWith("data_governance/file_manifests/assets/") }
        val manifest = JsonValue.parseObject(provider.objects.getValue(manifestKey).decodeToString())
        val entry = ((manifest["entries"] as JsonValue.Object)[path.value] as JsonValue.Object)
        val cipherHash = (entry["cipher_sha256"] as JsonValue.Text).value
        val cipherKey = (entry["object_key"] as JsonValue.Text).value
        assertEquals("data_governance/asset_objects/$cipherHash", cipherKey)
        assertArrayEquals(bytes.map { (it.toInt() xor 0x5a).toByte() }.toByteArray(), provider.objects.getValue(cipherKey))

        local.delete()
        provider.put(
            SyncWireCodec.changeKey("desktop", 1u, 1u, "op", false),
            SyncBatchCodec.encode(SyncBatch(listOf(row), "desktop", 3u, 1u, "desktop", null)),
        )
        val adapter = CapturingAdapter { applied ->
            assertEquals(attachmentId, applied.single().recordId())
            assertArrayEquals(bytes, local.readBytes())
        }
        incoming(provider, adapter, encrypted).download("s328-encrypted-download")
        assertEquals(1, adapter.applied)
    }

    @Test fun corruptedExistingObjectIsNeverOverwrittenOrPublished() = runBlocking {
        val provider = MemoryObjectProvider().apply { objects[objectKey] = byteArrayOf(1, 2, 3) }
        val local = File(activeRoot, "chat_attachments/$attachmentId/$hash")
        local.parentFile!!.mkdirs()
        local.writeBytes(bytes)
        val failure = assertThrows(SyncFailure::class.java) {
            runBlocking {
                ChatAssetTransfer(provider, PlainSyncPayload, "android-device", activeRoot)
                    .beforePublish(listOf(row), "s328-preserve-corrupt")
            }
        }
        assertEquals("INVALID_REPOSITORY", failure.error.name)
        assertArrayEquals(byteArrayOf(1, 2, 3), provider.objects.getValue(objectKey))
        assertTrue(provider.objects.keys.none { it.startsWith("data_governance/file_manifests/assets/") })
    }

    @Test fun emptyAttachmentSelectionPerformsNoProviderOperations() = runBlocking {
        val provider = MemoryObjectProvider()
        val assets = ChatAssetTransfer(provider, PlainSyncPayload, "android-device", activeRoot)
        assets.beforeApply(emptyList(), "s328-empty")
        assets.beforePublish(emptyList(), "s328-empty")
        assertTrue(provider.events.isEmpty())
    }

    @Test fun rejectsWrongDatabaseAndFinalDeleteDoesNotRequestAnAsset() = runBlocking {
        val provider = MemoryObjectProvider()
        val assets = ChatAssetTransfer(provider, PlainSyncPayload, "android-device", activeRoot)
        val wrongDatabase = JsonValue.parseObject(row.literal().replace("\"database_name\":\"chat_v2\"", "\"database_name\":\"vfs\""))
        val wrongOwner = assertThrows(SyncFailure::class.java) {
            runBlocking { assets.beforePublish(listOf(wrongDatabase), "s328-wrong-database") }
        }
        assertEquals("INVALID_REPOSITORY", wrongOwner.error.name)
        assertTrue(provider.events.isEmpty())

        val deleted = JsonValue.parseObject(row.literal().replace("\"operation\":\"Insert\"", "\"operation\":\"Delete\""))
        assets.beforeApply(listOf(row, deleted), "s328-last-delete")
        assertTrue(provider.events.isEmpty())
    }

    @Test fun damagedLocalAttachmentMapsToStorageAndIsNeverPublishedOrReplaced() = runBlocking {
        val provider = MemoryObjectProvider()
        val local = File(activeRoot, "chat_attachments/$attachmentId/$hash")
        local.parentFile!!.mkdirs()
        val damaged = bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        local.writeBytes(damaged)

        val failure = assertThrows(SyncFailure::class.java) {
            runBlocking {
                ChatAssetTransfer(provider, PlainSyncPayload, "android-device", activeRoot)
                    .beforePublish(listOf(row), "s328-damaged-local")
            }
        }

        assertEquals("STORAGE", failure.error.name)
        assertArrayEquals(damaged, local.readBytes())
        assertTrue(provider.objects.isEmpty())
    }

    @Test fun acceptsFrozenTombstoneEventAndRejectsChangedPayloadHash() = runBlocking {
        val key = "data_governance/tombstone-events/assets/68693d02ab4fbb23/" +
            "00000000000000000007-b8684a60dc245923ec425e59c5e6fe575e4a078ebf290e8e95d9e1264e4d8335.json"
        val event = frozenTombstoneEvent()
        val provider = MemoryObjectProvider().apply {
            addRemoteAsset(this)
            objects[key] = event.toByteArray()
        }
        val snapshot = ChatAssetManifests(provider, PlainSyncPayload).read()
        assertTrue(path.value !in snapshot.entries)
        assertEquals("2026-12-13T00:00:00Z", snapshot.tombstones.getValue(path.value).deletedAt)

        val damagedProvider = MemoryObjectProvider().apply {
            addRemoteAsset(this)
            objects[key] = event.replace(
                "9063b89a9ba321d8d3d0f3c446341fdcedeacb79321186cab3e4ceaf3a2c76e0",
                "0063b89a9ba321d8d3d0f3c446341fdcedeacb79321186cab3e4ceaf3a2c76e0",
            ).toByteArray()
        }
        val failure = assertThrows(SyncFailure::class.java) {
            runBlocking { ChatAssetManifests(damagedProvider, PlainSyncPayload).read() }
        }
        assertEquals("INVALID_REPOSITORY", failure.error.name)
    }

    @Test fun listedButMissingTombstoneFailsBeforeAnyAssetOrRowPublication() = runBlocking {
        val provider = MemoryObjectProvider().apply {
            addRemoteAsset(this)
            objects["data_governance/file_manifests/blobs/untouched.json"] = byteArrayOf(9, 8, 7)
            listedKeys += "data_governance/tombstone-events/assets/missing/ghost.json"
        }
        val originalOtherDomain = provider.objects.getValue("data_governance/file_manifests/blobs/untouched.json").copyOf()
        val local = File(activeRoot, "chat_attachments/$attachmentId/$hash")
        local.parentFile!!.mkdirs()
        local.writeBytes(bytes)
        val failure = assertThrows(SyncFailure::class.java) {
            runBlocking {
                ChatAssetTransfer(provider, PlainSyncPayload, "android-device", activeRoot)
                    .beforePublish(listOf(row), "s328-missing-tombstone")
            }
        }
        assertEquals("INVALID_REPOSITORY", failure.error.name)
        assertTrue(provider.events.none { it.startsWith("put:") })
        assertArrayEquals(originalOtherDomain, provider.objects.getValue("data_governance/file_manifests/blobs/untouched.json"))
    }

    private fun frozenTombstoneEvent(): String = """
        {"format_version":4,"seq":7,"device_id":"desktop","operation_id":"b8684a60dc245923ec425e59c5e6fe575e4a078ebf290e8e95d9e1264e4d8335","kind":"assets","object_id":"${path.value}","deleted_at":"2026-12-13T00:00:00Z","size":30,"relative_path":null,"payload_hash":"9063b89a9ba321d8d3d0f3c446341fdcedeacb79321186cab3e4ceaf3a2c76e0"}
    """.trimIndent()

    private fun incoming(
        provider: MemoryObjectProvider,
        adapter: CapturingAdapter,
        codec: com.deepstudent.services.sync.backend.SyncPayloadCodec = PlainSyncPayload,
    ) = ChangeTransfer(
        provider,
        Compression,
        State(),
        adapter,
        "android",
        codec = codec,
        publication = PublicationOptions(batchAssets = ChatAssetTransfer(provider, codec, "android", activeRoot)),
    )

    private fun putBatch(provider: MemoryObjectProvider, change: JsonValue.Object) {
        provider.objects[SyncWireCodec.changeKey("desktop", 1u, 1u, "op", false)] =
            SyncBatchCodec.encode(SyncBatch(listOf(change), "desktop", 3u, 1u, "desktop", null))
    }

    private class FakeEncryptedCodec : com.deepstudent.services.sync.backend.SyncPayloadCodec {
        override val encrypted = true
        override fun encode(bytes: ByteArray, blob: Boolean): ByteArray = bytes.copyOf()
        override fun decode(bytes: ByteArray, blob: Boolean): ByteArray = bytes.copyOf()
        override fun encodeBlob(input: java.io.InputStream, output: java.io.OutputStream) {
            transform(input, output)
        }
        override fun decodeBlob(input: java.io.InputStream, output: java.io.OutputStream) {
            transform(input, output)
        }
        private fun transform(input: java.io.InputStream, output: java.io.OutputStream) {
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                for (index in 0 until count) buffer[index] = (buffer[index].toInt() xor 0x5a).toByte()
                output.write(buffer, 0, count)
            }
        }
    }
}
