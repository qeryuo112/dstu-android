package com.deepstudent.features.skills.data

import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackagePath
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_ARCHIVE
import com.deepstudent.features.skills.api.SkillPackageProblem.UNKNOWN_INSTALLATION
import com.deepstudent.features.skills.backend.SkillPackageScan
import com.deepstudent.features.skills.backend.SkillPackageSource
import com.deepstudent.services.backup.api.RestoreArchive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes

internal const val MAX_SKILL_ZIP_BYTES = 64L * 1024 * 1024
internal const val MAX_SKILL_FILE_BYTES = 8L * 1024 * 1024
internal const val SKILL_MANIFEST_PATH = "SKILL.md"

/** Host supplies authorized private files and the platform's CheckedZipArchive opener. */
class ZipSkillPackageSource(installations: Map<SkillInstallationId, File>, private val openArchive: (File) -> RestoreArchive) :
    SkillPackageSource {
    private val files = installations.toMap()

    override fun installations(): List<SkillInstallationId> = files.keys.toList()

    override fun <T : Any> scan(
        installationId: SkillInstallationId,
        selectFile: SkillPackagePath?,
        readManifest: (InputStream) -> T,
    ): SkillPackageScan<T> {
        val file = files[installationId] ?: throw SkillPackageException(UNKNOWN_INSTALLATION)
        return checkedArchive {
            checkArchiveCancellation()
            val state = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!state.isRegularFile || state.size() !in 1..MAX_SKILL_ZIP_BYTES) invalidArchive()
            openArchive(file).use { archive -> ZipSkillContent(archive).scan(selectFile, readManifest) }
        }
    }

    private inline fun <T> checkedArchive(block: () -> T): T = try {
        block()
    } catch (_: IOException) {
        checkArchiveCancellation()
        invalidArchive()
    } catch (_: IllegalArgumentException) {
        invalidArchive()
    } catch (_: SecurityException) {
        invalidArchive()
    }
}

internal fun checkArchiveCancellation() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("Skill archive reading cancelled")
}

internal fun invalidArchive(): Nothing = throw SkillPackageException(INVALID_ARCHIVE)
