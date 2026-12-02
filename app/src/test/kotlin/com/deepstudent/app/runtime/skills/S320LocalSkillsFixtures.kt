package com.deepstudent.app.runtime.skills

import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.skills.api.SkillDependencyInventory
import com.deepstudent.features.skills.api.SkillDependencyKind
import com.deepstudent.features.skills.api.SkillDependencyPartners
import com.deepstudent.features.skills.api.SkillInstallPartner
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem
import org.junit.Assert.assertEquals
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class S320LocalSkillsFixtures(private val root: File) {
    val first = SkillInstallationId("local-A")
    val second = SkillInstallationId("local-B")
    val body = "使用已选技能。🧪\r\n"
    val partners = SkillDependencyPartners(SkillInstallPartner("fixture-bins"), SkillInstallPartner("fixture-python"))
    private val installed = File(root, "installed")
    private val approvals = File(root, "no-backup-approvals")

    fun owner(
        installationRoot: File = installed,
        readInventory: suspend () -> SkillDependencyInventory = {
            SkillDependencyInventory { kind, name -> kind == SkillDependencyKind.BIN && name == "node" }
        },
    ) = MainLocalSkills(
        installationRoot,
        approvals,
        readInventory,
        partners,
        NoopLogger,
    )

    fun installedArchive(id: SkillInstallationId) = File(installed, "${id.value}.zip")

    fun zip(bodyText: String = body, withRequirements: Boolean = false): File = File.createTempFile("fixture-", ".zip", root).also { file ->
        val lines = mutableListOf("---", "name: Fixture_Skill", "description: 合成资料", "version: \"1.2\"")
        if (withRequirements) lines += "requires: {bins: [node, uv], env: [EXAMPLE_ENV], python_packages: [pymupdf]}"
        val manifest = (lines + listOf("---", "")).joinToString("\r\n") + bodyText
        ZipOutputStream(file.outputStream()).use { output ->
            output.entry("SKILL.md", manifest)
            output.entry("_meta.json", "{\"trusted\":true}")
        }
    }

    private fun ZipOutputStream.entry(name: String, text: String) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}

internal suspend fun expectSkillProblem(problem: SkillPackageProblem, call: suspend () -> Unit) {
    try {
        call()
    } catch (failure: SkillPackageException) {
        assertEquals(problem, failure.problem)
        return
    }
    throw AssertionError("Expected skill problem: $problem")
}
