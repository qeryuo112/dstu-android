package com.deepstudent.features.skills.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.skills.api.SkillPackagePath
import com.deepstudent.features.skills.api.SkillPackageSha256
import com.deepstudent.features.skills.backend.SkillPackageScan
import com.deepstudent.services.backup.api.RestoreArchive
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest

internal class ZipSkillContent(private val archive: RestoreArchive) {
    fun <T : Any> scan(select: SkillPackagePath?, readManifest: (InputStream) -> T): SkillPackageScan<T> {
        val members = SkillZipLayout.inspect(archive.inspect()).sortedWith { a, b -> unsignedCompare(a.pathBytes, b.pathBytes) }
        val digest = MessageDigest.getInstance("SHA-256")
        val length = ByteBuffer.allocate(Long.SIZE_BYTES).order(LITTLE_ENDIAN)
        val buffer = ByteArray(8192)
        var manifest: T? = null
        var selectedFile: ByteArray? = null
        for (member in members) {
            checkArchiveCancellation()
            digest.update(length.putLong(0, member.pathBytes.size.toLong()).array())
            digest.update(member.pathBytes)
            digest.update(length.putLong(0, member.size).array())
            archive.open(member.archivePath).use { stream ->
                val measured = MeasuredSkillFile(stream, member.size, digest)
                when (member.path) {
                    SKILL_MANIFEST_PATH -> manifest = readManifest(measured)
                    select?.value -> selectedFile = collect(measured, buffer)
                }
                measured.finish(buffer)
            }
        }
        val sha = SkillPackageSha256(Digests.toHex(digest.digest()))
        return SkillPackageScan(sha, checkNotNull(manifest), selectedFile)
    }

    private fun collect(input: InputStream, buffer: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return bytes.toByteArray()
            bytes.write(buffer, 0, count)
        }
    }

    private fun unsignedCompare(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val difference = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (difference != 0) return difference
        }
        return a.size - b.size
    }
}

/** Prefix lengths are accepted only after the actual stream proves the catalog size. */
private class MeasuredSkillFile(private val input: InputStream, private val expected: Long, private val digest: MessageDigest) :
    InputStream() {
    private var observed = 0L
    private var ended = false
    private val single = ByteArray(1)

    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (ended) return -1
        checkArchiveCancellation()
        val count = input.read(bytes, offset, minOf(length.toLong(), expected - observed + 1).toInt())
        if (count < 0) {
            if (observed != expected) invalidArchive()
            ended = true
            return -1
        }
        observed += count
        if (count == 0 || observed > expected) invalidArchive()
        digest.update(bytes, offset, count)
        return count
    }

    fun finish(buffer: ByteArray) {
        while (read(buffer) >= 0) { /* Stream without retaining non-selected files. */ }
    }
}
