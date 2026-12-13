package com.deepstudent.services.resources.data.assets

import com.deepstudent.core.common.id.Digests
import com.deepstudent.services.resources.api.ChatAttachmentId
import com.deepstudent.services.resources.api.ChatAttachmentPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class S328ChatAttachmentAssetTest {
    private val root = Files.createTempDirectory("s328-chat-asset").toFile()
    private val store = ChatAttachmentAssetStore(root)
    private val bytes = "s328 independent branch copy".toByteArray()
    private val hash = Digests.sha256Hex(bytes)
    private val source = ChatAttachmentPath.build(ChatAttachmentId.parse("att_source"), hash)
    private val destination = ChatAttachmentPath.build(ChatAttachmentId.parse("att_copy"), hash)

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun copiesVerifiedBytesToNewOwnerAndRemovesOnlyTheCopy() = runBlocking {
        store.install(source, bytes, 1024)

        assertTrue(store.copy(source, destination, bytes.size.toLong(), 1024))
        assertFalse(store.copy(source, destination, bytes.size.toLong(), 1024))
        assertArrayEquals(bytes, store.read(source, bytes.size.toLong(), 1024))
        assertArrayEquals(bytes, store.read(destination, bytes.size.toLong(), 1024))
        assertFalse(
            Files.isSameFile(
                root.toPath().resolve("chat_attachments/${source.attachmentId.value}/$hash"),
                root.toPath().resolve("chat_attachments/${destination.attachmentId.value}/$hash"),
            ),
        )

        store.remove(destination, bytes.size.toLong(), 1024)

        assertTrue(Files.exists(root.toPath().resolve("chat_attachments/${source.attachmentId.value}/$hash"), NOFOLLOW_LINKS))
        assertFalse(Files.exists(root.toPath().resolve("chat_attachments/${destination.attachmentId.value}/$hash"), NOFOLLOW_LINKS))
    }

    @Test fun concurrentCopiesFromIndependentStoresPublishOnlyOneFileWithoutTemporaryFiles() = runBlocking {
        store.install(source, bytes, 1024)
        val first = ChatAttachmentAssetStore(root)
        val second = ChatAttachmentAssetStore(root)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)

        val results = coroutineScope {
            val copies = listOf(first, second).map { candidate ->
                async(Dispatchers.IO) {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    candidate.copy(source, destination, bytes.size.toLong(), 1024)
                }
            }
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS))
            } finally {
                start.countDown()
            }
            copies.awaitAll()
        }

        assertEquals(1, results.count { it })
        assertEquals(1, results.count { !it })
        assertArrayEquals(bytes, second.read(destination, bytes.size.toLong(), 1024))
        assertFalse(
            Files.list(root.toPath().resolve("chat_attachments").resolve(destination.attachmentId.value)).use { paths ->
                paths.anyMatch { it.fileName.toString().endsWith(".tmp") }
            },
        )
    }

    @Test fun rejectsCorruptTargetAppearingDuringStagingAndPreservesItsBytes() = runBlocking {
        val target = root.toPath().resolve("chat_attachments/${destination.attachmentId.value}/$hash")
        val corrupt = bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }

        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                store.installFrom(destination, bytes.size.toLong(), 1024) { output, checkpoint ->
                    output.write(bytes)
                    Files.write(target, corrupt, CREATE_NEW, WRITE)
                    checkpoint()
                }
            }
        }
        assertArrayEquals(corrupt, target.toFile().readBytes())
        assertFalse(
            Files.list(target.parent).use { paths ->
                paths.anyMatch { it.fileName.toString().endsWith(".tmp") }
            },
        )
    }
}
