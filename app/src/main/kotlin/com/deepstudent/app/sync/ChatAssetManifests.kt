package com.deepstudent.app.sync

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.RustText
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.resources.api.assets.AssetFileManifest
import com.deepstudent.services.resources.api.assets.AssetManifestEntry
import com.deepstudent.services.resources.api.assets.AssetTombstoneEntry
import com.deepstudent.services.resources.api.assets.AssetTombstoneManifest
import com.deepstudent.services.resources.backend.assets.AssetManifestCodec
import com.deepstudent.services.resources.backend.assets.AssetTombstoneWireCodec
import com.deepstudent.services.sync.api.SyncError
import com.deepstudent.services.sync.backend.ObjectProvider
import com.deepstudent.services.sync.backend.SyncFailure
import com.deepstudent.services.sync.backend.SyncObjectLimits
import com.deepstudent.services.sync.backend.SyncPayloadCodec
import kotlinx.coroutines.CancellationException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.UUID

internal data class ChatAssetSnapshot(
    val entries: MutableMap<String, AssetManifestEntry>,
    val tombstones: Map<String, AssetTombstoneEntry>,
)

private data class TombstoneEventIdentity(
    val version: Long,
    val sequence: ULong,
    val deviceId: String,
    val operationId: String,
    val kind: String,
)

private data class TombstoneEventAsset(val logical: String, val deletedAt: String, val size: ULong?, val relativePath: String?)

internal class ChatAssetManifests(private val provider: ObjectProvider, private val codec: SyncPayloadCodec) {
    suspend fun read(): ChatAssetSnapshot {
        val manifests = mutableListOf<AssetFileManifest>()
        readManifest(LEGACY_ASSET_MANIFEST)?.let(manifests::add)
        for (key in listed(ASSET_MANIFEST_PREFIX)) readManifest(key, required = true)?.let(manifests::add)
        val entries = linkedMapOf<String, AssetManifestEntry>()
        for (manifest in manifests) {
            for ((key, candidate) in manifest.entries) {
                val existing = entries[key]
                if (existing == null || wins(candidate, existing)) entries[key] = candidate
            }
        }
        val tombstones = readTombstones()
        entries.entries.removeAll { (key, value) -> tombstones[key]?.let { !timestampAfter(value.updatedAt, it.deletedAt) } == true }
        return ChatAssetSnapshot(entries, tombstones)
    }

    suspend fun publish(base: Map<String, AssetManifestEntry>, changes: Map<String, AssetManifestEntry>) {
        if (changes.isEmpty()) return
        val latest = read()
        val updates = changes.mapNotNull { (key, candidate) ->
            prepareEntry(key, candidate, base[key], latest)
        }.toMap()
        if (updates.isNotEmpty()) writeManifest(updates)
    }

    private fun prepareEntry(
        key: String,
        candidate: AssetManifestEntry,
        before: AssetManifestEntry?,
        latest: ChatAssetSnapshot,
    ): Pair<String, AssetManifestEntry>? {
        val current = latest.entries[key]
        if (current != before && current?.sha256 != candidate.sha256) invalid()
        val tombstone = latest.tombstones[key]
        if (tombstone != null && !timestampAfter(candidate.updatedAt, tombstone.deletedAt)) invalid()
        if (sameContent(candidate, current)) return null
        return key to candidate.copy(
            revision = current?.revision?.let(::nextRevision) ?: 1uL,
            baseSha256 = current?.sha256,
        )
    }

    private suspend fun writeManifest(entries: Map<String, AssetManifestEntry>) {
        val bytes = AssetManifestCodec.encode(AssetFileManifest(entries, Instant.now().toString()))
        val wire = codec.encode(bytes)
        try {
            SyncObjectLimits.requirePayload(wire)
            putVerified("$ASSET_MANIFEST_PREFIX/${UUID.randomUUID()}.json", wire)
        } finally {
            if (wire !== bytes) wire.fill(0)
        }
    }

    private fun sameContent(candidate: AssetManifestEntry, current: AssetManifestEntry?): Boolean =
        current != null && candidate.sha256 == current.sha256 && candidate.size == current.size &&
            candidate.cipher == current.cipher && candidate.objectKey == current.objectKey

    private suspend fun readManifest(key: String, required: Boolean = false): AssetFileManifest? {
        val bytes = provider.getBounded(key, SyncObjectLimits.WIRE_BYTES)
        if (bytes == null) {
            if (required) invalid()
            return null
        }
        val decoded = codec.decode(bytes)
        return try {
            AssetManifestCodec.decode(decoded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            invalid()
        } finally {
            if (decoded !== bytes) decoded.fill(0)
        }
    }

    private suspend fun readTombstones(): Map<String, AssetTombstoneEntry> {
        val manifests = mutableListOf<AssetTombstoneManifest>()
        readTombstone(LEGACY_ASSET_TOMBSTONE)?.let(manifests::add)
        for (key in listed(ASSET_TOMBSTONE_PREFIX)) readTombstone(key, required = true)?.let(manifests::add)
        for (key in listed(ASSET_EVENT_PREFIX)) {
            readEvent(key, required = true)?.let { (logical, entry) ->
                manifests += AssetTombstoneManifest(mapOf(logical to entry))
            }
        }
        val merged = linkedMapOf<String, AssetTombstoneEntry>()
        for (manifest in manifests) {
            for ((key, candidate) in manifest.entries) {
                val existing = merged[key]
                if (existing == null || timestampAfter(candidate.deletedAt, existing.deletedAt)) merged[key] = candidate
            }
        }
        return merged
    }

    private suspend fun readTombstone(key: String, required: Boolean = false): AssetTombstoneManifest? {
        val bytes = provider.getBounded(key, SyncObjectLimits.WIRE_BYTES)
        if (bytes == null) {
            if (required) invalid()
            return null
        }
        val decoded = codec.decode(bytes)
        return try {
            AssetTombstoneWireCodec.decode(decoded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            invalid()
        } finally {
            if (decoded !== bytes) decoded.fill(0)
        }
    }

    private suspend fun readEvent(key: String, required: Boolean = false): Pair<String, AssetTombstoneEntry>? {
        val bytes = provider.getBounded(key, SyncObjectLimits.WIRE_BYTES)
        if (bytes == null) {
            if (required) invalid()
            return null
        }
        val decoded = codec.decode(bytes)
        return try {
            parseEvent(key, JsonValue.parseObject(decoded.decodeToString(throwOnInvalidSequence = true)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            invalid()
        } finally {
            if (decoded !== bytes) decoded.fill(0)
        }
    }

    private fun parseEvent(key: String, event: JsonValue.Object): Pair<String, AssetTombstoneEntry> {
        val identity = TombstoneEventIdentity(
            integer(event, "format_version"),
            unsigned(event, "seq"),
            text(event, "device_id"),
            text(event, "operation_id"),
            text(event, "kind"),
        )
        val asset = TombstoneEventAsset(
            text(event, "object_id"),
            text(event, "deleted_at"),
            optionalUnsigned(event["size"]),
            JsonFields.optionalString(event, "relative_path"),
        )
        val payloadHash = text(event, "payload_hash")
        if (identity.version != EVENT_VERSION || identity.sequence == 0uL || identity.kind != "assets" ||
            identity.operationId != eventOperationId(identity.kind, identity.deviceId, asset.logical, asset.deletedAt) ||
            !eventPathMatches(key, identity.deviceId, identity.sequence, identity.operationId) ||
            eventPayloadHash(identity, asset) != payloadHash
        ) {
            invalid()
        }
        return asset.logical to AssetTombstoneEntry(asset.deletedAt, identity.deviceId, asset.size)
    }

    private suspend fun listed(prefix: String): List<String> = provider.list(prefix)
        .filter { it.startsWith(prefix) && it.endsWith(".json") }.sorted()

    private suspend fun putVerified(key: String, bytes: ByteArray) {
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

    private fun wins(candidate: AssetManifestEntry, existing: AssetManifestEntry): Boolean = when {
        candidate.revision != existing.revision -> candidate.revision > existing.revision
        timestampAfter(candidate.updatedAt, existing.updatedAt) -> true
        candidate.updatedAt == existing.updatedAt -> candidate.sha256 > existing.sha256
        else -> false
    }

    private fun nextRevision(value: ULong): ULong {
        if (value == ULong.MAX_VALUE) throw SyncFailure(SyncError.LIMIT_EXCEEDED)
        return value + 1u
    }

    private fun eventOperationId(kind: String, device: String, logical: String, deleted: String): String =
        Digests.sha256Hex(eventFields(kind, device, logical, deleted))

    private fun eventFields(vararg values: String): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        for (value in values) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            output.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(bytes.size.toLong()).array())
            output.write(bytes)
        }
        return output.toByteArray()
    }

    private fun eventPayloadHash(identity: TombstoneEventIdentity, asset: TombstoneEventAsset): String {
        val output = java.io.ByteArrayOutputStream()
        output.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(identity.version.toInt()).array())
        output.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(identity.sequence.toLong()).array())
        output.write(eventFields(identity.deviceId, identity.operationId, identity.kind, asset.logical, asset.deletedAt))
        appendOptionalUnsigned(output, asset.size)
        appendOptionalText(output, asset.relativePath)
        return Digests.sha256Hex(output.toByteArray())
    }

    private fun appendOptionalUnsigned(output: java.io.ByteArrayOutputStream, value: ULong?) {
        if (value == null) {
            output.write(0)
        } else {
            output.write(1)
            output.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value.toLong()).array())
        }
    }

    private fun appendOptionalText(output: java.io.ByteArrayOutputStream, value: String?) {
        if (value == null) {
            output.write(0)
        } else {
            val bytes = value.toByteArray(Charsets.UTF_8)
            output.write(1)
            output.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(bytes.size.toLong()).array())
            output.write(bytes)
        }
    }

    private fun eventPathMatches(key: String, device: String, sequence: ULong, operation: String): Boolean {
        val hashPrefix = Digests.sha256HexUtf8(device).take(16)
        val cleaned = device.map { if (it in "/\\:*?\"<>|") '_' else it }.joinToString("")
        val legacy = RustText.trim(cleaned).ifEmpty { "unknown-device" }
        val filename = "${sequence.toString().padStart(20, '0')}-$operation.json"
        return key == "$ASSET_EVENT_PREFIX$hashPrefix/$filename" || key == "$ASSET_EVENT_PREFIX$legacy/$filename"
    }

    private fun timestampAfter(candidate: String, reference: String): Boolean = chatAssetTimestampAfter(candidate, reference)

    private fun text(value: JsonValue.Object, key: String): String = (value[key] as? JsonValue.Text)?.value ?: invalid()

    private fun integer(value: JsonValue.Object, key: String): Long = (value[key] as? JsonValue.Number)?.asLongOrNull() ?: invalid()

    private fun unsigned(value: JsonValue.Object, key: String): ULong =
        (value[key] as? JsonValue.Number)?.literal?.toULongOrNull() ?: invalid()

    private fun optionalUnsigned(value: JsonValue?): ULong? = when (value) {
        null, JsonValue.Null -> null
        is JsonValue.Number -> value.literal.toULongOrNull() ?: invalid()
        else -> invalid()
    }

    private fun invalid(): Nothing = throw SyncFailure(SyncError.INVALID_REPOSITORY)

    private companion object {
        const val LEGACY_ASSET_MANIFEST = "data_governance/assets_manifest.json"
        const val ASSET_MANIFEST_PREFIX = "data_governance/file_manifests/assets"
        const val LEGACY_ASSET_TOMBSTONE = "data_governance/tombstones/assets.json"
        const val ASSET_TOMBSTONE_PREFIX = "data_governance/tombstones/assets/"
        const val ASSET_EVENT_PREFIX = "data_governance/tombstone-events/assets/"
        const val EVENT_VERSION = 4L
    }
}
