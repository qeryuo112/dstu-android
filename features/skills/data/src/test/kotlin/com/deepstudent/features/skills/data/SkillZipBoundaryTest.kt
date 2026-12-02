package com.deepstudent.features.skills.data

import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.platform.backupzip.CheckedZipArchive
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkillZipBoundaryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun refusesPortableFileAndDirectoryShadowing() {
        val file = folder.newFile("fixture.zip")
        ZipOutputStream(file.outputStream()).use { output ->
            for (name in listOf("SKILL.md", "assets/Part", "assets/PART/")) {
                output.putNextEntry(ZipEntry(name))
                if (name == "SKILL.md") output.write("---\nname: Fixture\n---\n".toByteArray())
                output.closeEntry()
            }
        }
        assertThrows(Exception::class.java) { inspectSkillArchive(file) }
    }

    private fun inspectSkillArchive(file: File) {
        val id = SkillInstallationId("fixture")
        ZipSkillPackageSource(mapOf(id to file), ::CheckedZipArchive).scan(id, null) { it.readBytes() }
    }
}
