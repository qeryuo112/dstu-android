package com.deepstudent.services.resources.data.assets

import com.deepstudent.core.common.id.Digests
import com.deepstudent.services.resources.api.ChatAttachmentId
import com.deepstudent.services.resources.api.ChatAttachmentPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

class ChatAttachmentAssetTest {
    private val root = Files.createTempDirectory("chat-asset-store").toFile()
    private val store = ChatAttachmentAssetStore(root)
    private val bytes = "attachment transfer bytes".toByteArray()
    private val hash = Digests.sha256Hex(bytes)
    private val path = ChatAttachmentPath.build(ChatAttachmentId.parse("att_store"), hash)
    private val localPath = root.toPath().resolve("chat_attachments/${path.attachmentId.value}/$hash")

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun installsReadsAndIdempotentlyVerifiesExactBytes() = runBlocking {
        store.install(path, bytes, 1024)
        store.install(path, bytes, 1024)
        assertArrayEquals(bytes, store.read(path, bytes.size.toLong(), 1024))
        store.verify(path, bytes.size.toLong(), 1024)
    }

    @Test fun rejectsDamageSizeMismatchLimitAndSymlinkWithoutReplacingOriginal() = runBlocking {
        store.install(path, bytes, 1024)
        val corrupt = bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(IllegalStateException::class.java) { runBlocking { store.install(path, corrupt, 1024) } }
        assertThrows(IllegalStateException::class.java) { runBlocking { store.read(path, (bytes.size + 1).toLong(), 1024) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.install(path, bytes, (bytes.size - 1).toLong()) } }
        assertArrayEquals(bytes, localPath.toFile().readBytes())

        val symlinkRoot = Files.createTempDirectory(root.toPath(), "linked-root-")
        val link = root.toPath().resolve("linked-active")
        Files.createSymbolicLink(link, symlinkRoot)
        val linkedStore = ChatAttachmentAssetStore(link.toFile())
        val linkedPath = ChatAttachmentPath.build(ChatAttachmentId.parse("att_link"), hash)
        assertThrows(IllegalStateException::class.java) { runBlocking { linkedStore.install(linkedPath, bytes, 1024) } }
        assertFalse(Files.exists(symlinkRoot.resolve("chat_attachments"), NOFOLLOW_LINKS))
    }

    @Test fun cancellationLeavesNoPartialFileAndPreservesPreexistingBytes() = runBlocking {
        val cancellation = assertThrows(CancellationException::class.java) {
            runBlocking {
                val context = currentCoroutineContext()
                store.installFrom(path, bytes.size.toLong(), 1024) { output, checkpoint ->
                    output.write(bytes, 0, 4)
                    context.cancel()
                    checkpoint()
                }
            }
        }
        assertTrue(cancellation is CancellationException)
        assertFalse(Files.exists(localPath, NOFOLLOW_LINKS))
        assertFalse(
            Files.list(root.toPath().resolve("chat_attachments").resolve(path.attachmentId.value)).use { paths ->
                paths.anyMatch { it.fileName.toString().endsWith(".tmp") }
            },
        )
        store.install(path, bytes, 1024)
        val corrupt = bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(IllegalStateException::class.java) { runBlocking { store.install(path, corrupt, 1024) } }
        assertArrayEquals(bytes, localPath.toFile().readBytes())
    }
}
