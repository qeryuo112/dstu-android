package com.deepstudent.features.skills.data

import com.deepstudent.features.skills.api.SkillDependencyKind
import com.deepstudent.features.skills.api.SkillDependencyPartners
import com.deepstudent.features.skills.api.SkillInstallPartner
import com.deepstudent.features.skills.api.SkillInstallSuggestion
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackagePath
import com.deepstudent.features.skills.api.SkillPackageProblem.NOT_TRUSTED
import com.deepstudent.features.skills.api.SkillPackageProblem.STALE_SELECTION
import com.deepstudent.features.skills.api.SkillTrust
import com.deepstudent.features.skills.backend.SkillPackageService
import com.deepstudent.platform.backupzip.CheckedZipArchive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkillPackageServiceTest {
    @get:Rule val folder = TemporaryFolder()

    private val a = SkillInstallationId("private-A")
    private val b = SkillInstallationId("private-B")
    private val auxiliary = SkillPackagePath("references/辅助.txt")
    private val partners = SkillDependencyPartners(SkillInstallPartner("fixture-bins"), SkillInstallPartner("fixture-python"))

    @Test
    fun selectedTrustedReadAndDependencyPresenceAreSeparate() {
        val zip = folder.newFile()
        writePackage(zip, "pymupdf")
        val service = service(mapOf(a to zip), folder.newFolder())
        val metadata = service.list().packages.single()
        assertEquals(metadata, service.inspect(a))
        assertEquals("TestFixture", metadata.manifest.name.value)
        assertEquals("合成资料", metadata.manifest.description)
        assertEquals(SkillTrust.UNTRUSTED, metadata.trust)
        assertEquals(listOf(SkillInstallSuggestion(SkillDependencyKind.BIN, "rg", partners.bins)), metadata.plan.missingBins)
        assertEquals(listOf("EXAMPLE_ENV"), metadata.plan.environmentToConfigure)
        assertEquals(
            listOf(SkillInstallSuggestion(SkillDependencyKind.PYTHON_PACKAGE, "pymupdf", partners.pythonPackages)),
            metadata.plan.missingPythonPackages,
        )
        expect(NOT_TRUSTED) { service.loadBody(metadata.key) }
        expect(NOT_TRUSTED) { service.readTrustedFile(metadata.key, auxiliary) }

        assertEquals(SkillTrust.TRUSTED, service.approval.setTrust(metadata.key, true))
        val body = service.loadBody(metadata.key)
        assertEquals(metadata.key, body.source)
        assertEquals("仅按需读取。\r\n", body.text)
        assertArrayEquals("合成附件\n".toByteArray(), service.readTrustedFile(metadata.key, auxiliary))
        assertFalse(service.inspect(a).plan.satisfied)
    }

    @Test
    fun privateApprovalSurvivesReopeningButNeverFollowsPackageBytesOrUpdates() {
        val fileA = folder.newFile()
        val fileB = folder.newFile()
        writePackage(fileA, "pymupdf")
        fileA.copyTo(fileB, overwrite = true)
        val files = mapOf(a to fileA, b to fileB)
        val store = folder.newFolder()
        val first = service(files, store)
        val original = first.inspect(a).key
        first.approval.setTrust(original, true)

        val reopened = service(files, store)
        assertEquals(SkillTrust.TRUSTED, reopened.inspect(a).trust)
        assertEquals(original.packageSha256, reopened.inspect(b).key.packageSha256)
        assertEquals(SkillTrust.UNTRUSTED, reopened.inspect(b).trust)
        assertEquals(SkillTrust.UNTRUSTED, service(files, folder.newFolder()).inspect(a).trust)
        expect(NOT_TRUSTED) { reopened.loadBody(reopened.inspect(b).key) }

        writePackage(fileA, "pillow")
        val changed = reopened.inspect(a)
        assertEquals(SkillTrust.UNTRUSTED, changed.trust)
        assertFalse(original.packageSha256 == changed.key.packageSha256)
        expect(STALE_SELECTION) { reopened.loadBody(original) }
        expect(STALE_SELECTION) { reopened.approval.setTrust(original, true) }
        assertEquals(SkillTrust.TRUSTED, reopened.approval.setTrust(changed.key, true))
        assertEquals(SkillTrust.UNTRUSTED, reopened.approval.setTrust(changed.key, false))
        assertEquals(SkillTrust.UNTRUSTED, service(files, store).inspect(a).trust)
        expect(NOT_TRUSTED) { service(files, store).readTrustedFile(changed.key, auxiliary) }
    }

    private fun expect(problem: com.deepstudent.features.skills.api.SkillPackageProblem, call: () -> Unit) {
        assertEquals(problem, assertThrows(SkillPackageException::class.java, call).problem)
    }

    private fun service(files: Map<SkillInstallationId, File>, store: File) = SkillPackageService(
        ZipSkillPackageSource(files, ::CheckedZipArchive),
        { kind, name -> kind == SkillDependencyKind.BIN && name == "node" },
        FileSkillTrustStore(store),
        partners,
    )

    private fun writePackage(file: File, python: String) {
        val files = mapOf(
            "skill.md" to
                "---\r\nname: TestFixture\r\ndescription: 合成资料\r\nrequires: {bins: [node, rg], env: [EXAMPLE_ENV], python_packages: [$python]}\r\n---\r\n仅按需读取。\r\n",
            auxiliary.value to "合成附件\n",
            "_meta.json" to "{\"trusted\":true}",
        )
        ZipOutputStream(file.outputStream()).use { output ->
            files.forEach { (name, content) ->
                output.putNextEntry(ZipEntry(name))
                output.write(content.toByteArray())
                output.closeEntry()
            }
        }
    }
}
