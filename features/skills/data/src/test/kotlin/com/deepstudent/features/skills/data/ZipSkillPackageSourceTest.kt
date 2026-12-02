package com.deepstudent.features.skills.data

import com.deepstudent.features.skills.api.SkillDependencyPartners
import com.deepstudent.features.skills.api.SkillInstallPartner
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_ARCHIVE
import com.deepstudent.features.skills.backend.SkillPackageService
import com.deepstudent.platform.backupzip.CheckedZipArchive
import com.deepstudent.services.backup.api.ArchiveCatalog
import com.deepstudent.services.backup.api.ArchiveEntry
import com.deepstudent.services.backup.api.ArchiveEntryKind
import com.deepstudent.services.backup.api.RestoreArchive
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

class ZipSkillPackageSourceTest {
    @get:Rule val folder = TemporaryFolder()

    private val installation = SkillInstallationId("fixture")
    private val manifest = "---\nname: Fixture\ndescription: example\n---\nbody\n".toByteArray()

    @Test
    fun rootAndWrappedZipWithDifferentLayoutsHaveIdenticalContentIdentity() {
        val root = zip(Entry("SKILL.md", manifest), Entry("references/资料.txt", byteArrayOf(1, 2)))
        val wrapped = zip(Entry("包/", mode = DIRECTORY), Entry("包/references/资料.txt", byteArrayOf(1, 2)), Entry("包/skill.md", manifest))
        val first = service(root).inspect(installation).key
        val second = service(wrapped).inspect(installation).key
        assertEquals(first.packageSha256, second.packageSha256)
        assertEquals("09b61294912fc3db0d56b636b89422b7f69ce0576523bc19e82be307832b34e4", first.packageSha256.value)
    }

    @Test
    fun refusesCaseFoldedDirectoryAndFileCollisions() {
        val file = Entry("assets/Part")
        val directory = Entry("assets/PART/", mode = DIRECTORY)
        val child = Entry("assets/Part/item")
        for (entries in listOf(listOf(file, directory), listOf(file, child), listOf(child, Entry("assets/pArT/other")))) {
            assertInvalid(zip(Entry("SKILL.md", manifest), *entries.toTypedArray()))
        }
    }

    @Test
    fun refusesSpecialEntriesAndNonPortableOrAmbiguousLayouts() {
        val invalid = listOf(
            Entry("references/link", mode = SYMLINK),
            Entry("references/fifo", mode = FIFO),
            Entry("references/COM1.txt"),
            Entry("references/name."),
            Entry("references/${"很".repeat(86)}"),
            Entry("references/bad\u0085name"),
            Entry("references/../item"),
            Entry("/assets/item"),
            Entry("references/bad\\name"),
            Entry("not-in-layout.txt"),
            Entry("another/SKILL.md", manifest),
        )
        invalid.forEach { assertInvalid(zip(Entry("SKILL.md", manifest), it)) }
        assertInvalid(zip(Entry("wrapper/SKILL.md", manifest), Entry("README.md")))
    }

    @Test
    fun refusesMalformedUtf8ManifestAsARealArchiveWithoutOfferingItInTheCatalog() {
        val file = zip(Entry("SKILL.md", manifest + byteArrayOf(0xff.toByte())))
        val packages = service(file)
        assertEquals(emptyList<Any>(), packages.list().packages)
        assertEquals(com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_MANIFEST, packages.list().rejected.single().problem)
    }

    @Test
    fun verifiesObservedByteCountAndStopsAtTheFirstByteOverTheLimit() {
        val file = zip(Entry("SKILL.md", manifest))
        val oversized = CountedBytes(8 * 1024 * 1024 + 500)
        val archive = syntheticArchive(oversized, 8L * 1024 * 1024)
        val failure = assertThrows(SkillPackageException::class.java) {
            source(file) { archive }.scan(installation, null) { it.readBytes() }
        }
        assertEquals(INVALID_ARCHIVE, failure.problem)
        assertEquals(8 * 1024 * 1024 + 1, oversized.observed)
    }

    private fun syntheticArchive(extra: InputStream, declared: Long): RestoreArchive = object : RestoreArchive {
        override fun inspect() = ArchiveCatalog(
            listOf(
                ArchiveEntry("SKILL.md", ArchiveEntryKind.FILE, manifest.size.toLong()),
                ArchiveEntry("assets/fixture.bin", ArchiveEntryKind.FILE, declared),
            ),
        )

        override fun open(path: String) = if (path == "SKILL.md") ByteArrayInputStream(manifest) else extra

        override fun close() = Unit
    }

    private fun service(file: File) = SkillPackageService(
        source(file),
        { _, _ -> false },
        FileSkillTrustStore(folder.newFolder()),
        SkillDependencyPartners(SkillInstallPartner("fixture-bins"), SkillInstallPartner("fixture-python")),
    )

    private fun source(file: File, openArchive: (File) -> RestoreArchive = ::CheckedZipArchive) =
        ZipSkillPackageSource(mapOf(installation to file), openArchive)

    private fun assertInvalid(file: File) {
        val failure = assertThrows(SkillPackageException::class.java) { service(file).inspect(installation) }
        assertEquals(INVALID_ARCHIVE, failure.problem)
    }

    private fun zip(vararg entries: Entry): File = folder.newFile().also { file ->
        ZipArchiveOutputStream(file).use { output ->
            for (entry in entries) {
                val item = ZipArchiveEntry(entry.path).apply { unixMode = entry.mode }
                output.putArchiveEntry(item)
                output.write(entry.content)
                output.closeArchiveEntry()
            }
        }
    }

    private data class Entry(val path: String, val content: ByteArray = byteArrayOf(), val mode: Int = 0x81A4)

    private class CountedBytes(private val limit: Int) : InputStream() {
        var observed = 0
            private set

        override fun read(): Int {
            if (observed >= limit) return -1
            observed++
            return 0
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (observed >= limit) return -1
            val count = minOf(length, limit - observed)
            bytes.fill(0, offset, offset + count)
            observed += count
            return count
        }
    }

    private companion object {
        const val DIRECTORY = 0x41ED
        const val SYMLINK = 0xA1FF
        const val FIFO = 0x11A4
    }
}
