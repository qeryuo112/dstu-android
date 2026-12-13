package com.deepstudent.services.resources.data.assets

import com.deepstudent.core.common.id.Digests
import com.deepstudent.services.resources.api.ChatAttachmentPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.DigestOutputStream
import java.security.MessageDigest

class ChatAttachmentAssetStore(private val activeRoot: File) {
    private companion object {
        val publishMutex = Mutex()
    }

    suspend fun read(path: ChatAttachmentPath, expectedSize: Long, maxBytes: Long): ByteArray = withContext(Dispatchers.IO) {
        val target = target(path, expectedSize, maxBytes, create = false)
        val context = currentCoroutineContext()
        readVerified(target, path, expectedSize) { context.ensureActive() }
    }

    suspend fun verify(path: ChatAttachmentPath, expectedSize: Long, maxBytes: Long) {
        withContext(Dispatchers.IO) {
            val target = target(path, expectedSize, maxBytes, create = false)
            val context = currentCoroutineContext()
            verifyFile(target, path, expectedSize) { context.ensureActive() }
        }
    }

    suspend fun install(path: ChatAttachmentPath, bytes: ByteArray, maxBytes: Long) =
        installFrom(path, bytes.size.toLong(), maxBytes) { output, checkpoint ->
            ByteArrayInputStream(bytes).use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    checkpoint()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        }

    suspend fun installFrom(
        path: ChatAttachmentPath,
        expectedSize: Long,
        maxBytes: Long,
        copy: suspend (OutputStream, () -> Unit) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            installStaged(path, expectedSize, maxBytes, copy)
        }
    }

    suspend fun copy(source: ChatAttachmentPath, destination: ChatAttachmentPath, expectedSize: Long, maxBytes: Long): Boolean {
        var created = false
        var destinationDirectory: Path? = null
        try {
            return withContext(Dispatchers.IO) {
                val sourceFile = target(source, expectedSize, maxBytes, create = false)
                val context = currentCoroutineContext()
                val checkpoint = { context.ensureActive() }
                verifyFile(sourceFile, source, expectedSize, checkpoint)
                val destinationFile = target(destination, expectedSize, maxBytes, create = true)
                destinationDirectory = destinationFile.parent
                require(sourceFile != destinationFile) { "chat attachment copy must have a new owner" }
                created = installStaged(destination, expectedSize, maxBytes) { output, step ->
                    Files.newInputStream(sourceFile, READ, NOFOLLOW_LINKS).use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            step()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                created
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching {
                    if (created) removeVerified(destination, expectedSize, maxBytes)
                    destinationDirectory?.let(::removeEmptyOwner)
                }.onFailure(failure::addSuppressed)
            }
            throw failure
        }
    }

    suspend fun remove(path: ChatAttachmentPath, expectedSize: Long, maxBytes: Long) = withContext(Dispatchers.IO) {
        removeVerified(path, expectedSize, maxBytes)
    }

    private suspend fun installStaged(
        path: ChatAttachmentPath,
        expectedSize: Long,
        maxBytes: Long,
        copy: suspend (OutputStream, () -> Unit) -> Unit,
    ): Boolean {
        val target = target(path, expectedSize, maxBytes, create = true)
        val context = currentCoroutineContext()
        val checkpoint = { context.ensureActive() }
        val staged = Files.createTempFile(target.parent, ".chat-asset-", ".tmp")
        var created = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(Files.newOutputStream(staged, WRITE, NOFOLLOW_LINKS), digest).use { output ->
                val bounded = BoundedOutputStream(output, expectedSize, checkpoint)
                copy(bounded, checkpoint)
                bounded.flush()
                check(bounded.written == expectedSize) { "chat attachment size mismatch" }
            }
            check(Files.size(staged) == expectedSize && Digests.toHex(digest.digest()) == path.sha256) {
                "chat attachment hash mismatch"
            }
            checkpoint()
            FileChannel.open(staged, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
            created = publishMutex.withLock {
                checkpoint()
                if (Files.notExists(target, NOFOLLOW_LINKS)) {
                    Files.move(staged, target, ATOMIC_MOVE)
                    true
                } else {
                    false
                }
            }
            verifyFile(target, path, expectedSize, checkpoint)
            if (created) FileChannel.open(target.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
            return created
        } catch (failure: Throwable) {
            if (created) Files.deleteIfExists(target)
            throw failure
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    private suspend fun removeVerified(path: ChatAttachmentPath, expectedSize: Long, maxBytes: Long) {
        val target = target(path, expectedSize, maxBytes, create = false)
        val context = currentCoroutineContext()
        verifyFile(target, path, expectedSize) { context.ensureActive() }
        Files.delete(target)
        removeEmptyOwner(target.parent)
        FileChannel.open(target.parent.parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    private fun removeEmptyOwner(directory: Path) {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(directory).use { contents ->
            if (!contents.iterator().hasNext()) Files.deleteIfExists(directory)
        }
    }

    private fun target(path: ChatAttachmentPath, size: Long, maxBytes: Long, create: Boolean): Path {
        val parsed = ChatAttachmentPath.parse(path.value)
        require(parsed == path) { "chat attachment path fields changed" }
        require(size >= 0 && maxBytes >= 0 && size <= maxBytes) { "chat attachment exceeds byte budget" }
        val root = activeRoot.toPath().toAbsolutePath().normalize()
        check(Files.isDirectory(root, NOFOLLOW_LINKS)) { "invalid private asset root" }
        val chat = childDirectory(root.resolve("chat_attachments"), create)
        val owner = childDirectory(chat.resolve(parsed.attachmentId.value), create)
        return owner.resolve(parsed.sha256)
    }

    private fun childDirectory(path: Path, create: Boolean): Path {
        if (create) {
            try {
                Files.createDirectory(path)
            } catch (_: FileAlreadyExistsException) {
                Unit
            }
        }
        if (!create && !Files.exists(path, NOFOLLOW_LINKS)) throw java.nio.file.NoSuchFileException(path.toString())
        check(Files.isDirectory(path, NOFOLLOW_LINKS)) { "invalid chat attachment directory" }
        return path
    }

    private fun readVerified(path: Path, logical: ChatAttachmentPath, expectedSize: Long, checkpoint: () -> Unit): ByteArray {
        require(expectedSize <= Int.MAX_VALUE) { "chat attachment exceeds in-memory read limit" }
        val output = ByteArrayOutputStream(expectedSize.toInt())
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                checkpoint()
                val count = input.read(buffer)
                if (count < 0) break
                copied += count
                check(copied <= expectedSize) { "chat attachment exceeds expected size" }
                digest.update(buffer, 0, count)
                output.write(buffer, 0, count)
            }
        }
        check(copied == expectedSize && Digests.toHex(digest.digest()) == logical.sha256) {
            "chat attachment bytes failed verification"
        }
        return output.toByteArray()
    }

    private fun verifyFile(path: Path, logical: ChatAttachmentPath, expectedSize: Long, checkpoint: () -> Unit) {
        if (!Files.exists(path, NOFOLLOW_LINKS)) throw java.nio.file.NoSuchFileException(path.toString())
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == expectedSize) {
            "invalid chat attachment asset"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                checkpoint()
                val count = input.read(buffer)
                if (count < 0) break
                copied += count
                check(copied <= expectedSize) { "chat attachment exceeds expected size" }
                digest.update(buffer, 0, count)
            }
        }
        check(copied == expectedSize && Digests.toHex(digest.digest()) == logical.sha256) {
            "chat attachment asset hash mismatch"
        }
    }

    private class BoundedOutputStream(private val output: OutputStream, private val limit: Long, private val checkpoint: () -> Unit) :
        OutputStream() {
        var written: Long = 0
            private set

        override fun write(value: Int) {
            checkpoint()
            check(written < limit) { "chat attachment exceeds expected size" }
            output.write(value)
            written++
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            checkpoint()
            check(length.toLong() <= limit - written) { "chat attachment exceeds expected size" }
            output.write(bytes, offset, length)
            written += length
        }

        override fun flush() = output.flush()
    }
}
