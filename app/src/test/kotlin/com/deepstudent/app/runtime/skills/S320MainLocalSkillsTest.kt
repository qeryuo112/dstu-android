package com.deepstudent.app.runtime.skills

import com.deepstudent.features.skills.api.SkillDependencyKind
import com.deepstudent.features.skills.api.SkillInstallSuggestion
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageProblem.INSTALLATION_STORE_UNAVAILABLE
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_ARCHIVE
import com.deepstudent.features.skills.api.SkillPackageProblem.NOT_TRUSTED
import com.deepstudent.features.skills.api.SkillPackageProblem.STALE_SELECTION
import com.deepstudent.features.skills.api.SkillPackageProblem.UNSATISFIED_REQUIREMENTS
import com.deepstudent.features.skills.api.SkillTrust
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class S320MainLocalSkillsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun metadataIsUntrustedUntilExplicitApprovalAndSelectionIsLocalToTheSession() = runBlocking {
        val fixture = S320LocalSkillsFixtures(folder.root)
        val skills = fixture.owner()
        val installed = skills.importZip(fixture.first, fixture.zip()::inputStream)
        assertEquals(listOf(installed), skills.list().packages)
        assertTrue(skills.list().rejected.isEmpty())
        assertEquals(installed, skills.inspect(fixture.first))
        assertEquals("Fixture_Skill", installed.manifest.name.value)
        assertEquals("合成资料", installed.manifest.description)
        assertTrue(installed.plan.satisfied)
        assertEquals(SkillTrust.UNTRUSTED, installed.trust)
        expectSkillProblem(NOT_TRUSTED) { skills.select("sess_first", installed.key) }
        assertNull(skills.selectedBody("sess_first"))

        assertEquals(SkillTrust.TRUSTED, skills.setTrust(installed.key, true))
        assertNull(skills.selectedBody("sess_first"))
        skills.select("sess_first", installed.key)
        val body = checkNotNull(skills.selectedBody("sess_first"))
        assertEquals(installed.key, body.source)
        assertEquals(fixture.body, body.text)
        assertNull(skills.selectedBody("sess_other"))

        val reopened = fixture.owner()
        assertEquals(SkillTrust.TRUSTED, reopened.inspect(fixture.first).trust)
        assertNull(reopened.selectedBody("sess_first"))
        reopened.select("sess_first", installed.key)
        assertEquals(fixture.body, reopened.selectedBody("sess_first")?.text)
    }

    @Test
    fun approvedPackageWithMissingDependenciesReturnsTypedPlanButCannotBeSelected() = runBlocking {
        val fixture = S320LocalSkillsFixtures(folder.root)
        val skills = fixture.owner()
        val installed = skills.importZip(fixture.first, fixture.zip(withRequirements = true)::inputStream)
        assertEquals(SkillTrust.TRUSTED, skills.setTrust(installed.key, true))
        val approved = skills.inspect(fixture.first)
        assertEquals(SkillTrust.TRUSTED, approved.trust)
        assertFalse(approved.plan.satisfied)
        assertEquals(listOf(SkillInstallSuggestion(SkillDependencyKind.BIN, "uv", fixture.partners.bins)), approved.plan.missingBins)
        assertEquals(listOf("EXAMPLE_ENV"), approved.plan.environmentToConfigure)
        assertEquals(
            listOf(SkillInstallSuggestion(SkillDependencyKind.PYTHON_PACKAGE, "pymupdf", fixture.partners.pythonPackages)),
            approved.plan.missingPythonPackages,
        )
        expectSkillProblem(UNSATISFIED_REQUIREMENTS) { skills.select("sess_first", installed.key) }
        assertNull(skills.selectedBody("sess_first"))
    }

    @Test
    fun replacementAndIdenticalCopyDoNotInheritTrustAndRevocationSurvivesReopen() = runBlocking {
        val fixture = S320LocalSkillsFixtures(folder.root)
        val skills = fixture.owner()
        val originalZip = fixture.zip()
        val original = skills.importZip(fixture.first, originalZip::inputStream)
        skills.setTrust(original.key, true)
        skills.select("sess_first", original.key)

        val copy = skills.importZip(fixture.second, originalZip::inputStream)
        assertEquals(original.key.packageSha256, copy.key.packageSha256)
        assertEquals(SkillTrust.UNTRUSTED, skills.inspect(fixture.second).trust)
        expectSkillProblem(NOT_TRUSTED) { skills.select("sess_other", copy.key) }

        val updatedZip = fixture.zip(bodyText = "更新正文。\r\n")
        val updated = skills.importZip(fixture.first, updatedZip::inputStream)
        assertNotEquals(original.key.packageSha256, updated.key.packageSha256)
        assertEquals(SkillTrust.UNTRUSTED, skills.inspect(fixture.first).trust)
        expectSkillProblem(STALE_SELECTION) { skills.selectedBody("sess_first") }

        assertEquals(SkillTrust.TRUSTED, skills.setTrust(updated.key, true))
        skills.select("sess_first", updated.key)
        assertEquals(SkillTrust.UNTRUSTED, skills.setTrust(updated.key, false))
        expectSkillProblem(NOT_TRUSTED) { skills.selectedBody("sess_first") }
        val reopened = fixture.owner()
        assertEquals(SkillTrust.UNTRUSTED, reopened.inspect(fixture.first).trust)
        expectSkillProblem(NOT_TRUSTED) { reopened.select("sess_first", updated.key) }
    }

    @Test
    fun invalidUpdatePreservesOriginalAndPathRejectionDoesNotOpenOrTouchExternalFile() = runBlocking {
        val fixture = S320LocalSkillsFixtures(folder.root)
        val skills = fixture.owner()
        val zip = fixture.zip()
        val original = skills.importZip(fixture.first, zip::inputStream)
        skills.setTrust(original.key, true)
        val invalid = "not a ZIP".toByteArray()
        expectSkillProblem(INVALID_ARCHIVE) { skills.importZip(fixture.first, invalid::inputStream) }
        assertArrayEquals(zip.readBytes(), fixture.installedArchive(fixture.first).readBytes())
        val reopened = fixture.owner()
        val preserved = reopened.inspect(fixture.first)
        assertEquals(original.key, preserved.key)
        assertEquals(SkillTrust.TRUSTED, preserved.trust)

        val external = fixture.zip(bodyText = "另一个合成文件。\r\n")
        val externalBytes = external.readBytes()
        val linkedArchive = fixture.installedArchive(fixture.second).toPath()
        Files.createSymbolicLink(linkedArchive, external.toPath())
        expectSkillProblem(INVALID_ARCHIVE) { reopened.inspect(fixture.second) }
        var opened = false
        val open = {
            opened = true
            zip.inputStream()
        }
        expectSkillProblem(INVALID_ARCHIVE) { reopened.importZip(fixture.second, open) }
        assertFalse(opened)
        assertEquals(external.toPath(), Files.readSymbolicLink(linkedArchive))
        assertArrayEquals(externalBytes, external.readBytes())

        val externalDir = folder.newFolder("outside-installations")
        val linkedDir = File(folder.root, "redirected-installations")
        Files.createSymbolicLink(linkedDir.toPath(), externalDir.toPath())
        val redirected = fixture.owner(installationRoot = linkedDir)
        expectSkillProblem(INSTALLATION_STORE_UNAVAILABLE) { redirected.importZip(SkillInstallationId("redirected"), open) }
        assertFalse(opened)
        assertTrue(externalDir.list().orEmpty().isEmpty())
    }
}
