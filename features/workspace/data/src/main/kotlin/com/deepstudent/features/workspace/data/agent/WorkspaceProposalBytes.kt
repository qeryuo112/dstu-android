package com.deepstudent.features.workspace.data.agent

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.workspace.api.agent.WorkspaceStagedContent
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID

/** Only the slot owner supplies the directory; the logical path never enters any file operation. */
class WorkspaceProposalBytes(directory: File) {
    private val root = directory.toPath().toAbsolutePath().normalize()

    fun write(id: UUID, input: InputStream, check: () -> Unit): WorkspaceStagedContent {
        check()
        checkDirectory(create = true)
        val temporary = Files.createTempFile(root, ".writing-", ".tmp")
        try {
            val contents = FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS).use { file ->
                copy(input, Channels.newOutputStream(file), MAX_BYTES, check).also { file.force(true) }
            }
            check()
            val target = path(id)
            check(Files.notExists(target, NOFOLLOW_LINKS)) { "stage identity is already in use" }
            Files.move(temporary, target, ATOMIC_MOVE)
            try {
                forceDirectory(root)
                forceDirectory(root.parent)
            } catch (failure: Exception) {
                discardFailed(temporary = target, failure = failure)
                throw failure
            }
            return contents
        } catch (failure: Throwable) {
            discardFailed(temporary, failure)
            throw failure
        }
    }

    fun open(id: UUID): InputStream {
        checkDirectory(create = false)
        val path = path(id)
        check(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "stage is not a regular file" }
        return Files.newInputStream(path, READ, NOFOLLOW_LINKS)
    }

    fun copyTo(id: UUID, expected: WorkspaceStagedContent, output: OutputStream, check: () -> Unit) {
        val actual = open(id).use { copy(it, output, expected.size, check) }
        if (actual != expected) throw IOException("private workspace stage did not match its stored content")
    }

    fun discardFailed(id: UUID, failure: Throwable) {
        try {
            checkDirectory(create = false)
            discardFailed(path(id), failure)
        } catch (cleanup: Exception) {
            failure.addSuppressed(cleanup)
        }
    }

    private fun path(id: UUID): Path = root.resolve("$id.stage")

    private fun checkDirectory(create: Boolean) {
        check(Files.isDirectory(root.parent, NOFOLLOW_LINKS)) { "private workspace slot unavailable" }
        if (create) {
            try {
                Files.createDirectory(root)
            } catch (_: FileAlreadyExistsException) {
                // The no-follow check below still rejects a non-directory entry.
            }
        }
        check(Files.isDirectory(root, NOFOLLOW_LINKS)) { "private workspace stage unavailable" }
    }

    private fun forceDirectory(path: Path) = FileChannel.open(path, READ, NOFOLLOW_LINKS).use { it.force(true) }

    private fun discardFailed(temporary: Path, failure: Throwable) {
        try {
            Files.deleteIfExists(temporary)
        } catch (cleanup: IOException) {
            failure.addSuppressed(cleanup)
        }
    }

    companion object {
        const val MAX_BYTES = 64L * 1024 * 1024
    }
}

private fun copy(input: InputStream, output: OutputStream, limit: Long, check: () -> Unit): WorkspaceStagedContent {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    while (true) {
        check()
        val count = input.read(buffer)
        check()
        if (count < 0) break
        if (count == 0) throw IOException("workspace stream did not advance")
        size += count
        if (size > limit) throw DstuException(DstuError.validation("WORKSPACE_STAGE_LIMIT", "workspace proposal exceeds the byte limit"))
        output.write(buffer, 0, count)
        digest.update(buffer, 0, count)
    }
    return WorkspaceStagedContent(size, Digests.toHex(digest.digest()))
}
