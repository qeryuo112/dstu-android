package com.deepstudent.app.runtime.skills

import com.deepstudent.features.skills.api.SkillDependencyKind
import com.deepstudent.features.skills.api.SkillDependencyPartners
import com.deepstudent.features.skills.api.SkillInstallPartner
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackagePath
import com.deepstudent.features.skills.backend.SkillPackageService
import com.deepstudent.features.skills.data.FileSkillTrustStore
import com.deepstudent.features.skills.data.ZipSkillPackageSource
import com.deepstudent.platform.backupzip.CheckedZipArchive
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class S320SkillPackagesDeviceTestFixture(private val root: File) {
    val a = SkillInstallationId("local-A")
    val b = SkillInstallationId("local-B")
    val extra = SkillPackagePath("references/辅助.txt")
    val extraBytes = "合成附件\n".toByteArray()
    val body = "使用已选技能。🧪\r\n"
    val partners = SkillDependencyPartners(SkillInstallPartner("fixture-bins"), SkillInstallPartner("fixture-python"))

    fun service(files: Map<SkillInstallationId, File>, storeName: String = "local-approvals") = SkillPackageService(
        ZipSkillPackageSource(files, ::CheckedZipArchive),
        { kind, name -> kind == SkillDependencyKind.BIN && name == "node" },
        FileSkillTrustStore(File(root, storeName).apply { mkdir() }),
        partners,
    )

    fun manifest(pythonPackage: String = "pymupdf"): ByteArray = listOf(
        "---",
        "name: Fixture_Skill",
        "description: \"合成资料\"",
        "version: \"1.2\"",
        "requires: {bins: [node, uv], env: [EXAMPLE_ENV], python_packages: [$pythonPackage]}",
        "metadata:",
        "  openclaw:",
        "    requires:",
        "      bins:",
        "        - uv",
        "        - rg",
        "      python_packages: [pymupdf, pillow]",
        "---",
        "",
    ).joinToString("\r\n").plus(body).toByteArray()

    fun validZip(name: String, wrapped: Boolean = false, pythonPackage: String = "pymupdf"): File {
        val prefix = if (wrapped) "package/" else ""
        return zip(
            name,
            "${prefix}references/𐀀.txt" to "synthetic supplementary\n".toByteArray(),
            "${prefix}references/Ａ.txt" to "synthetic fullwidth\n".toByteArray(),
            "$prefix${extra.value}" to extraBytes,
            "${prefix}skill.md" to manifest(pythonPackage),
            "${prefix}_meta.json" to "{\"trusted\":true}".toByteArray(),
        )
    }

    fun zip(name: String, vararg files: Pair<String, ByteArray>): File = File(root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { output ->
            files.forEach { (entry, content) ->
                output.putNextEntry(ZipEntry(entry))
                output.write(content)
                output.closeEntry()
            }
        }
    }

    companion object {
        const val DIGEST = "905c2ae9678a9e7d5836623ce434bf70c0b91b88f1e3d9049b685f2671e12c61"
    }
}
