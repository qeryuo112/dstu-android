package com.deepstudent.app.runtime.skills

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.features.skills.api.SkillDependencyKind
import com.deepstudent.features.skills.api.SkillInstallSuggestion
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_ARCHIVE
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_MANIFEST
import com.deepstudent.features.skills.api.SkillPackageProblem.NOT_TRUSTED
import com.deepstudent.features.skills.api.SkillPackageProblem.STALE_SELECTION
import com.deepstudent.features.skills.api.SkillTrust
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class S320SkillPackagesDeviceTest {
    private lateinit var root: File
    private lateinit var fixture: S320SkillPackagesDeviceTestFixture

    @Before
    fun preparePrivateFixture() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.deepstudent.app.s2device", target.packageName)
        root = Files.createTempDirectory(target.filesDir.toPath(), "s320-fixture-").toFile()
        fixture = S320SkillPackagesDeviceTestFixture(root)
    }

    @After
    fun removeFixture() {
        if (::root.isInitialized) root.deleteRecursively()
    }

    @Test
    fun metadataBodyAndDependencyPlan() {
        val service = fixture.service(mapOf(fixture.a to fixture.validZip("demo.zip", wrapped = true)))
        val metadata = service.list().packages.single()
        assertEquals(metadata, service.inspect(fixture.a))
        assertEquals("Fixture_Skill", metadata.manifest.name.value)
        assertEquals("合成资料", metadata.manifest.description)
        assertEquals("1.2", metadata.manifest.version)
        assertEquals(listOf("node", "uv", "rg"), metadata.manifest.requires.bins)
        assertEquals(listOf("EXAMPLE_ENV"), metadata.manifest.requires.env)
        assertEquals(listOf("pymupdf", "pillow"), metadata.manifest.requires.pythonPackages)
        assertFalse(metadata.toString().contains(fixture.body.trim()))
        assertEquals(S320SkillPackagesDeviceTestFixture.DIGEST, metadata.key.packageSha256.value)
        assertEquals(SkillTrust.UNTRUSTED, metadata.trust)
        assertEquals(listOf("uv", "rg"), metadata.plan.missingBins.map { it.name })
        assertEquals(setOf(fixture.partners.bins), metadata.plan.missingBins.map { it.partner }.toSet())
        assertEquals(listOf("EXAMPLE_ENV"), metadata.plan.environmentToConfigure)
        assertEquals(
            listOf("pymupdf", "pillow").map {
                SkillInstallSuggestion(SkillDependencyKind.PYTHON_PACKAGE, it, fixture.partners.pythonPackages)
            },
            metadata.plan.missingPythonPackages,
        )
        assertEquals(NOT_TRUSTED, assertThrows(SkillPackageException::class.java) { service.loadBody(metadata.key) }.problem)
        assertEquals(
            NOT_TRUSTED,
            assertThrows(SkillPackageException::class.java) {
                service.readTrustedFile(metadata.key, fixture.extra)
            }.problem,
        )

        assertEquals(SkillTrust.TRUSTED, service.approval.setTrust(metadata.key, true))
        val loaded = service.loadBody(metadata.key)
        assertEquals(metadata.key, loaded.source)
        assertEquals(fixture.body, loaded.text)
        assertArrayEquals(fixture.extraBytes, service.readTrustedFile(metadata.key, fixture.extra))
        assertFalse(service.inspect(fixture.a).plan.satisfied)
    }

    @Test
    fun invalidPackagesNeverBecomeLoadable() {
        val invalid = listOf(
            fixture.zip("missing.zip", "README" to byteArrayOf(1)) to INVALID_ARCHIVE,
            fixture.zip("broken.zip", "SKILL.md" to "---\nname: Fixture\n---suffix\n".toByteArray()) to INVALID_MANIFEST,
            fixture.zip("requires.zip", "SKILL.md" to fixture.manifest("../example")) to INVALID_MANIFEST,
            fixture.zip("entry.zip", "SKILL.md" to fixture.manifest(), "references/../item" to byteArrayOf(1)) to INVALID_ARCHIVE,
            fixture.zip("duplicate.zip", "SKILL.md" to fixture.manifest(), "skill.MD" to fixture.manifest()) to INVALID_ARCHIVE,
            fixture.zip("large.zip", "SKILL.md" to fixture.manifest(), "assets/large" to ByteArray(8 * 1024 * 1024 + 1)) to INVALID_ARCHIVE,
        )
        for ((file, reason) in invalid) {
            val service = fixture.service(mapOf(fixture.a to file))
            val listing = service.list()
            assertEquals(emptyList<Any>(), listing.packages)
            assertEquals(fixture.a, listing.rejected.single().installationId)
            assertEquals(reason, listing.rejected.single().problem)
            assertEquals(reason, assertThrows(SkillPackageException::class.java) { service.inspect(fixture.a) }.problem)
        }
    }

    @Test
    fun trustIsLocalAndDigestBoundAcrossReopen() {
        val zipA = fixture.validZip("a.zip")
        val zipB = zipA.copyTo(File(root, "b.zip"))
        val inputs = mapOf(fixture.a to zipA, fixture.b to zipB)
        val first = fixture.service(inputs)
        val original = first.inspect(fixture.a).key
        assertEquals(S320SkillPackagesDeviceTestFixture.DIGEST, original.packageSha256.value)
        first.approval.setTrust(original, true)

        val reopened = fixture.service(inputs)
        assertEquals(SkillTrust.TRUSTED, reopened.inspect(fixture.a).trust)
        val copied = reopened.inspect(fixture.b)
        assertEquals(original.packageSha256, copied.key.packageSha256)
        assertEquals(SkillTrust.UNTRUSTED, copied.trust)
        assertEquals(SkillTrust.UNTRUSTED, fixture.service(inputs, "another-device").inspect(fixture.a).trust)
        assertFalse(reopened.inspect(fixture.a).plan.satisfied)

        fixture.validZip("a.zip", pythonPackage = "scikit-learn")
        val updated = reopened.inspect(fixture.a)
        assertFalse(original.packageSha256 == updated.key.packageSha256)
        assertEquals(SkillTrust.UNTRUSTED, updated.trust)
        assertEquals(STALE_SELECTION, assertThrows(SkillPackageException::class.java) { reopened.loadBody(original) }.problem)
        assertEquals(
            STALE_SELECTION,
            assertThrows(SkillPackageException::class.java) {
                reopened.approval.setTrust(original, true)
            }.problem,
        )
        reopened.approval.setTrust(updated.key, true)
        reopened.approval.setTrust(updated.key, false)
        val afterRevoke = fixture.service(inputs)
        assertEquals(SkillTrust.UNTRUSTED, afterRevoke.inspect(fixture.a).trust)
        assertEquals(NOT_TRUSTED, assertThrows(SkillPackageException::class.java) { afterRevoke.loadBody(updated.key) }.problem)
    }
}
