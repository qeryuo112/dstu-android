package com.deepstudent.features.skills.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageKey
import com.deepstudent.features.skills.api.SkillPackageProblem.TRUST_STORE_UNAVAILABLE
import com.deepstudent.features.skills.backend.SkillTrustStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ

/** Private host directory, independent of the installed archive and never backed up as package data. */
class FileSkillTrustStore(private val privateRoot: File) : SkillTrustStore {
    override fun isApproved(key: SkillPackageKey): Boolean = inStore {
        val record = pathFor(key)
        if (!regularRecordExists(record)) return@inStore false
        val expected = recordBytes(key)
        Files.newInputStream(record, READ, NOFOLLOW_LINKS).use { input ->
            expected.all { input.read() == it.toInt() } && input.read() == -1
        }
    }

    override fun setApproval(key: SkillPackageKey, approved: Boolean) = inStore {
        val record = pathFor(key)
        if (approved) {
            writeRecord(record, recordBytes(key))
        } else if (Files.deleteIfExists(record)) {
            syncDirectory()
        }
    }

    private fun writeRecord(record: Path, bytes: ByteArray) {
        val temporary = Files.createTempFile(privateRoot.toPath(), ".approval-", ".tmp")
        try {
            FileOutputStream(temporary.toFile()).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            checkArchiveCancellation()
            Files.move(temporary, record, ATOMIC_MOVE, REPLACE_EXISTING)
            syncDirectory()
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun syncDirectory() {
        FileChannel.open(privateRoot.toPath(), READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    private fun pathFor(key: SkillPackageKey): Path =
        privateRoot.toPath().resolve("${Digests.sha256HexUtf8(key.installationId.value)}.approval")

    private fun recordBytes(key: SkillPackageKey): ByteArray =
        "S320/1\n${key.installationId.value}\n${key.manifestId.value}\n${key.packageSha256.value}\n".toByteArray(Charsets.US_ASCII)

    private fun regularRecordExists(record: Path): Boolean = try {
        if (!Files.readAttributes(
                record,
                java.nio.file.attribute.BasicFileAttributes::class.java,
                NOFOLLOW_LINKS,
            ).isRegularFile
        ) {
            unavailable()
        }
        true
    } catch (_: NoSuchFileException) {
        false
    }

    private inline fun <T> inStore(block: () -> T): T {
        checkArchiveCancellation()
        if (!Files.isDirectory(privateRoot.toPath(), NOFOLLOW_LINKS)) unavailable()
        return try {
            block()
        } catch (_: IOException) {
            checkArchiveCancellation()
            unavailable()
        } catch (_: SecurityException) {
            unavailable()
        }
    }

    private fun unavailable(): Nothing = throw SkillPackageException(TRUST_STORE_UNAVAILABLE)
}
