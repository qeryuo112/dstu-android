package com.deepstudent.services.resources.data.assets

import com.deepstudent.core.common.id.Digests
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStreams
import com.deepstudent.services.resources.api.ChatAttachmentPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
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

/** Materializes the verified VFS attachment at the shared asset path, without modifying VFS. */
class ChatAttachmentAssetWriter(private val activeRoot: File, private val sources: AttachmentStreams) {
    suspend fun publish(source: AttachmentMetadata, logical: ChatAttachmentPath) = withContext(Dispatchers.IO) {
        require(logical.sha256 == source.sha256) { "chat attachment hash binding changed" }
        val active = currentCoroutineContext()
        val parent = directory(directory(activeRoot.toPath().resolve("chat_attachments")).resolve(logical.attachmentId.value))
        val target = parent.resolve(logical.sha256)
        if (Files.exists(target, NOFOLLOW_LINKS)) {
            verify(target, source, active::ensureActive)
            return@withContext
        }
        val staged = Files.createTempFile(parent, ".chat-", ".tmp")
        try {
            stage(source, staged, active::ensureActive)
            active.ensureActive()
            FileChannel.open(staged, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
            Files.move(staged, target, ATOMIC_MOVE)
            FileChannel.open(parent, READ, NOFOLLOW_LINKS).use { it.force(true) }
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    private suspend fun stage(source: AttachmentMetadata, file: Path, checkpoint: () -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        val copied = DigestOutputStream(Files.newOutputStream(file, WRITE, NOFOLLOW_LINKS), digest).use {
            sources.copyTo(source.id, it) { checkpoint() }
        }
        check(copied?.resourceId == source.resourceId && Files.size(file) == source.size && digest.hex() == source.sha256) {
            "chat attachment changed while staging"
        }
    }

    private fun verify(target: Path, source: AttachmentMetadata, checkpoint: () -> Unit) {
        check(Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) == source.size) { "invalid chat attachment asset" }
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(target, READ, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                checkpoint()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        check(digest.hex() == source.sha256) { "chat attachment asset hash mismatch" }
    }

    private fun directory(path: Path): Path {
        try {
            Files.createDirectory(path)
        } catch (_: FileAlreadyExistsException) { }
        check(Files.isDirectory(path, NOFOLLOW_LINKS)) { "invalid chat attachments directory" }
        return path
    }

    private fun MessageDigest.hex(): String = Digests.toHex(digest())
}
