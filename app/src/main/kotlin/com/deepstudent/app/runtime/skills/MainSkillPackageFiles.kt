package com.deepstudent.app.runtime.skills

import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem
import com.deepstudent.features.skills.api.SkillPackageProblem.INSTALLATION_STORE_UNAVAILABLE
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_ARCHIVE
import com.deepstudent.features.skills.api.SkillPackageProblem.TRUST_STORE_UNAVAILABLE
import com.deepstudent.features.skills.data.FileSkillTrustStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes

private const val ZIP_SUFFIX = ".zip"
private const val MAX_IMPORT_BYTES = 64L * 1024 * 1024

/** Both roots are supplied by the trusted App owner beneath existing private parents. */
internal class MainSkillPackageFiles(private val installationRoot: File, private val trustRoot: File) {
    fun installed(id: SkillInstallationId? = null): Map<SkillInstallationId, File> = fileAccess(INSTALLATION_STORE_UNAVAILABLE) {
        val root = directory(installationRoot, trustRoot, INSTALLATION_STORE_UNAVAILABLE)
        if (id == null) return@fileAccess catalog(root)
        val target = root.archive(id)
        if (attributes(target) == null) emptyMap() else mapOf(id to target.toFile())
    }

    fun approvals(): FileSkillTrustStore = fileAccess(TRUST_STORE_UNAVAILABLE) {
        FileSkillTrustStore(directory(trustRoot, installationRoot, TRUST_STORE_UNAVAILABLE).toFile())
    }

    fun <T> importZip(id: SkillInstallationId, open: () -> InputStream, validate: (File) -> T): T =
        fileAccess(INSTALLATION_STORE_UNAVAILABLE) {
            val root = directory(installationRoot, trustRoot, INSTALLATION_STORE_UNAVAILABLE)
            val target = root.archive(id)
            requireArchiveSlot(target)
            val staged = Files.createTempFile(root, ".skill-import-", ".tmp")
            try {
                stage(staged, open)
                val metadata = validate(staged.toFile())
                requireArchiveSlot(target)
                checkInterrupted()
                Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
                metadata
            } finally {
                Files.deleteIfExists(staged)
            }
        }

    private fun catalog(root: Path): Map<SkillInstallationId, File> = Files.newDirectoryStream(root, "*$ZIP_SUFFIX").use { stream ->
        stream.mapNotNull { path ->
            val id = try {
                SkillInstallationId(path.fileName.toString().removeSuffix(ZIP_SUFFIX))
            } catch (_: IllegalArgumentException) {
                return@mapNotNull null
            }
            id to path.toFile()
        }.sortedBy { it.first.value }.toMap()
    }

    private fun directory(root: File, otherRoot: File, problem: SkillPackageProblem): Path {
        val directory = root.toPath().toAbsolutePath()
        val other = otherRoot.toPath().toAbsolutePath().normalize()
        if (directory != directory.normalize() || directory.startsWith(other) || other.startsWith(directory)) reject(problem)
        val parent = directory.parent ?: reject(problem)
        var checked = parent.root
        for (component in parent) {
            checked = checked.resolve(component)
            if (!Files.isDirectory(checked, NOFOLLOW_LINKS)) reject(problem)
        }
        if (Files.notExists(directory, NOFOLLOW_LINKS)) Files.createDirectory(directory)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) reject(problem)
        return directory
    }

    private fun Path.archive(id: SkillInstallationId): Path = resolve(id.value + ZIP_SUFFIX)

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun requireArchiveSlot(target: Path) {
        val state = attributes(target) ?: return
        if (!state.isRegularFile) reject(INVALID_ARCHIVE)
    }

    private fun stage(staged: Path, open: () -> InputStream) {
        checkInterrupted()
        FileChannel.open(staged, WRITE, NOFOLLOW_LINKS).use { channel ->
            fileAccess(INVALID_ARCHIVE, open).use { input -> copyBounded(input, Channels.newOutputStream(channel)) }
            channel.force(true)
        }
    }

    private fun copyBounded(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var size = 0L
        while (true) {
            checkInterrupted()
            val length = minOf(buffer.size.toLong(), MAX_IMPORT_BYTES - size + 1).toInt()
            val count = fileAccess(INVALID_ARCHIVE) { input.read(buffer, 0, length) }
            if (count == -1) return
            size += count
            if (count <= 0 || size > MAX_IMPORT_BYTES) reject(INVALID_ARCHIVE)
            output.write(buffer, 0, count)
        }
    }

    private inline fun <T> fileAccess(problem: SkillPackageProblem, block: () -> T): T = try {
        checkInterrupted()
        block()
    } catch (_: IOException) {
        checkInterrupted()
        reject(problem)
    } catch (_: DirectoryIteratorException) {
        checkInterrupted()
        reject(problem)
    } catch (_: InvalidPathException) {
        reject(problem)
    } catch (_: SecurityException) {
        reject(problem)
    }

    private fun reject(problem: SkillPackageProblem): Nothing = throw SkillPackageException(problem)

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Local skill I/O cancelled")
    }
}
