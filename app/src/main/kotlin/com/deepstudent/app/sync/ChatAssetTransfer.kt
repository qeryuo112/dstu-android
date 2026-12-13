package com.deepstudent.app.sync

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.services.resources.api.ChatAttachmentPath
import com.deepstudent.services.resources.api.assets.AssetCipherFields
import com.deepstudent.services.resources.api.assets.AssetManifestEntry
import com.deepstudent.services.resources.data.assets.ChatAttachmentAssetStore
import com.deepstudent.services.sync.api.SyncError
import com.deepstudent.services.sync.backend.ObjectProvider
import com.deepstudent.services.sync.backend.SyncFailure
import com.deepstudent.services.sync.backend.SyncObjectLimits
import com.deepstudent.services.sync.backend.SyncPayloadCodec
import com.deepstudent.services.sync.backend.transfer.BatchAssets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.NoSuchFileException

internal class ChatAssetTransfer(
    private val provider: ObjectProvider,
    private val codec: SyncPayloadCodec,
    private val deviceId: String,
    activeRoot: java.io.File,
    private val logger: Logger = NoopLogger,
) : BatchAssets {
    private val files = ChatAttachmentAssetStore(activeRoot)
    private val manifests = ChatAssetManifests(provider, codec)

    override suspend fun beforeApply(changes: List<JsonValue.Object>, correlationId: String) {
        val assets = ChatAssetRows.from(changes)
        if (assets.isEmpty()) return
        measured("DOWNLOAD", correlationId, assets.size) {
            val remote = manifests.read()
            for (asset in assets) {
                currentCoroutineContext().ensureActive()
                val entry = remote.entries[asset.path.value] ?: invalid()
                verifyManifest(asset, entry)
                val tombstone = remote.tombstones[asset.path.value]
                if (tombstone != null && !assetTimestampAfter(entry.updatedAt, tombstone.deletedAt)) invalid()
                receive(asset, entry)
            }
        }
    }

    override suspend fun beforePublish(changes: List<JsonValue.Object>, correlationId: String) {
        val assets = ChatAssetRows.from(changes)
        if (assets.isEmpty()) return
        measured("UPLOAD", correlationId, assets.size) {
            val remote = manifests.read()
            val pending = linkedMapOf<String, AssetManifestEntry>()
            for (asset in assets) {
                currentCoroutineContext().ensureActive()
                val tombstone = remote.tombstones[asset.path.value]
                if (tombstone != null && !assetTimestampAfter(asset.updatedAt, tombstone.deletedAt)) invalid()
                val local = readLocal(asset)
                try {
                    val old = remote.entries[asset.path.value]
                    val entry = reuseRemote(asset, old, local) ?: send(asset, local)
                    if (!sameAsset(entry, old)) pending[asset.path.value] = entry
                } finally {
                    local.fill(0)
                }
            }
            manifests.publish(remote.entries, pending)
        }
    }

    private suspend fun receive(asset: ChatAssetReference, entry: AssetManifestEntry) {
        try {
            files.verify(asset.path, asset.size, MAX_ATTACHMENT_BYTES)
            return
        } catch (_: NoSuchFileException) {
            Unit
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SyncFailure) {
            throw failure
        } catch (_: Exception) {
            throw SyncFailure(SyncError.STORAGE)
        }
        val key = objectKey(entry, asset.path)
        val wire = provider.getBounded(key, SyncObjectLimits.WIRE_BYTES) ?: invalid()
        try {
            val plain = decodeObject(wire, entry, asset)
            try {
                try {
                    files.install(asset.path, plain, MAX_ATTACHMENT_BYTES)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: SyncFailure) {
                    throw failure
                } catch (_: Exception) {
                    throw SyncFailure(SyncError.STORAGE)
                }
            } finally {
                plain.fill(0)
            }
        } finally {
            wire.fill(0)
        }
    }

    private suspend fun readLocal(asset: ChatAssetReference): ByteArray = try {
        files.read(asset.path, asset.size, MAX_ATTACHMENT_BYTES)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: SyncFailure) {
        throw failure
    } catch (_: Exception) {
        throw SyncFailure(SyncError.STORAGE)
    }

    private suspend fun send(asset: ChatAssetReference, plain: ByteArray): AssetManifestEntry {
        val encoded = encodeObject(plain)
        try {
            val objectHash = Digests.sha256Hex(encoded)
            val key = "$ASSET_OBJECT_PREFIX/$objectHash"
            putObjectVerified(key, encoded)
            val cipher = if (codec.encrypted) AssetCipherFields(objectHash, encoded.size.toULong()) else AssetCipherFields()
            return AssetManifestEntry(
                sha256 = asset.path.sha256,
                size = asset.size.toULong(),
                updatedAt = asset.updatedAt,
                objectKey = key,
                baseSha256 = null,
                deviceId = deviceId,
                cipher = cipher,
            )
        } finally {
            encoded.fill(0)
        }
    }

    private fun encodeObject(plain: ByteArray): ByteArray {
        if (!codec.encrypted) return plain.copyOf().also(SyncObjectLimits::requirePayload)
        val output = BoundedAssetOutput(SyncObjectLimits.WIRE_BYTES)
        codec.encodeBlob(ByteArrayInputStream(plain), output)
        return output.toByteArray()
    }

    private fun decodeObject(wire: ByteArray, entry: AssetManifestEntry, asset: ChatAssetReference): ByteArray {
        if (Digests.sha256Hex(wire) != objectDigest(entry, asset.path)) invalid()
        return if (codec.encrypted) decodeEncryptedObject(wire, entry, asset) else decodePlainObject(wire, entry, asset)
    }

    private fun decodePlainObject(wire: ByteArray, entry: AssetManifestEntry, asset: ChatAssetReference): ByteArray {
        if (entry.cipher.sha256 != null || entry.cipher.size != null) {
            throw SyncFailure(SyncError.ENCRYPTION_MODE_MISMATCH)
        }
        if (wire.size.toLong() != asset.size || Digests.sha256Hex(wire) != asset.path.sha256) invalid()
        return wire.copyOf()
    }

    private fun decodeEncryptedObject(wire: ByteArray, entry: AssetManifestEntry, asset: ChatAssetReference): ByteArray {
        val expectedHash = entry.cipher.sha256 ?: throw SyncFailure(SyncError.ENCRYPTION_MODE_MISMATCH)
        val expectedSize = entry.cipher.size ?: throw SyncFailure(SyncError.ENCRYPTION_MODE_MISMATCH)
        if (expectedSize != wire.size.toULong() || expectedHash != Digests.sha256Hex(wire)) invalid()
        val output = BoundedAssetOutput(SyncObjectLimits.PAYLOAD_BYTES)
        codec.decodeBlob(ByteArrayInputStream(wire), output)
        return output.toByteArray().also { plain ->
            if (plain.size.toLong() != asset.size || Digests.sha256Hex(plain) != asset.path.sha256) {
                plain.fill(0)
                invalid()
            }
        }
    }

    private suspend fun putObjectVerified(key: String, bytes: ByteArray) {
        val existing = provider.getBounded(key, SyncObjectLimits.WIRE_BYTES)
        if (existing != null) {
            if (!existing.contentEquals(bytes)) invalid()
            return
        }
        try {
            provider.put(key, bytes, ifAbsent = true)
        } catch (failure: SyncFailure) {
            if (failure.error != SyncError.ALREADY_EXISTS) throw failure
        }
        if (provider.getBounded(key, SyncObjectLimits.WIRE_BYTES)?.contentEquals(bytes) != true) invalid()
    }

    private fun objectKey(entry: AssetManifestEntry, path: ChatAttachmentPath): String {
        val key = entry.objectKey ?: "$LEGACY_ASSET_PREFIX/${path.value}"
        if (key.length > MAX_OBJECT_KEY_BYTES || '\\' in key || '\u0000' in key) invalid()
        val parts = key.split('/')
        if (isContentAddressedKey(key, parts)) {
            if (parts[2] != objectDigest(entry, path)) invalid()
            return key
        }
        if (key != "$LEGACY_ASSET_PREFIX/${path.value}") invalid()
        return key
    }

    private fun isContentAddressedKey(key: String, parts: List<String>): Boolean =
        key.startsWith("$ASSET_OBJECT_PREFIX/") && parts.size == 3 && HASH.matches(parts[2])

    private fun objectDigest(entry: AssetManifestEntry, path: ChatAttachmentPath): String =
        if (codec.encrypted) entry.cipher.sha256 ?: throw SyncFailure(SyncError.ENCRYPTION_MODE_MISMATCH) else path.sha256

    private fun verifyManifest(asset: ChatAssetReference, entry: AssetManifestEntry) {
        if (entry.sha256 != asset.path.sha256 || entry.size != asset.size.toULong()) invalid()
        objectKey(entry, asset.path)
        if (codec.encrypted && (entry.cipher.sha256 == null || entry.cipher.size == null)) {
            throw SyncFailure(SyncError.ENCRYPTION_MODE_MISMATCH)
        }
        if (!codec.encrypted && (entry.cipher.sha256 != null || entry.cipher.size != null)) {
            throw SyncFailure(SyncError.ENCRYPTION_MODE_MISMATCH)
        }
    }

    private fun sameAsset(candidate: AssetManifestEntry, existing: AssetManifestEntry?): Boolean =
        existing != null && candidate.sha256 == existing.sha256 && candidate.size == existing.size &&
            candidate.cipher == existing.cipher && candidate.objectKey == existing.objectKey

    private suspend fun measured(stage: String, correlation: String, count: Int, block: suspend () -> Unit) {
        val started = System.nanoTime()
        var status = "ok"
        try {
            block()
        } catch (cancelled: CancellationException) {
            status = "cancelled"
            throw cancelled
        } catch (failure: Exception) {
            status = "failed"
            if (failure is SyncFailure) throw failure
            if (failure is NoSuchFileException) invalid()
            throw failure
        } finally {
            val fields = JsonValue.Object.Builder().put("owner", "sync/chat-assets")
                .put("stage", stage).put("status", status).put("count", count)
                .put("elapsedMs", (System.nanoTime() - started) / 1_000_000).build()
            runCatching {
                logger.log(
                    LogRecord(
                        LogLevel.INFO,
                        "sync.chat_assets",
                        correlationId =
                        runCatching { CorrelationId.parse(correlation) }.getOrNull(),
                        fields = fields,
                    ),
                )
            }
        }
    }

    private fun assetTimestampAfter(candidate: String, reference: String): Boolean = chatAssetTimestampAfter(candidate, reference)

    private fun invalid(): Nothing = throw SyncFailure(SyncError.INVALID_REPOSITORY)

    private class BoundedAssetOutput(private val limit: Int) : ByteArrayOutputStream() {
        override fun write(value: Int) {
            if (size() >= limit) throw SyncFailure(SyncError.LIMIT_EXCEEDED)
            super.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (length > limit - size()) throw SyncFailure(SyncError.LIMIT_EXCEEDED)
            super.write(bytes, offset, length)
        }
    }

    private companion object {
        val HASH = Regex("[0-9a-f]{64}")
        const val MAX_ATTACHMENT_BYTES = SyncObjectLimits.PAYLOAD_BYTES.toLong()
        const val ASSET_OBJECT_PREFIX = "data_governance/asset_objects"
        const val LEGACY_ASSET_PREFIX = "data_governance/assets"
        const val MAX_OBJECT_KEY_BYTES = 2048
    }

    private suspend fun reuseRemote(asset: ChatAssetReference, entry: AssetManifestEntry?, expected: ByteArray): AssetManifestEntry? {
        if (entry == null || entry.sha256 != asset.path.sha256 || entry.size != asset.size.toULong()) return null
        verifyManifest(asset, entry)
        val wire = provider.getBounded(objectKey(entry, asset.path), SyncObjectLimits.WIRE_BYTES) ?: invalid()
        val remote = decodeObject(wire, entry, asset)
        try {
            if (!remote.contentEquals(expected)) invalid()
            return entry
        } finally {
            remote.fill(0)
            wire.fill(0)
        }
    }
}
