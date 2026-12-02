package com.deepstudent.features.workspace.data.agent

import com.deepstudent.core.common.id.Digests
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.util.UUID

class WorkspaceProposalBytesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun cancelledStreamIsNotPublishedAndCompletedStageRemainsReadableAfterReopen() {
        val directory = folder.root.resolve("private-s319")
        val stages = WorkspaceProposalBytes(directory)
        val bytes = ByteArray(180_000) { (it % 127).toByte() }
        val cancelled = UUID.randomUUID()
        var read = false
        val source = object : InputStream() {
            override fun read(): Int = error("expected a chunked stream")

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = minOf(length, bytes.size)
                bytes.copyInto(buffer, offset, 0, count)
                read = true
                return count
            }
        }
        assertThrows(CancellationException::class.java) {
            stages.write(cancelled, source) { if (read) throw CancellationException("synthetic stream cancelled") }
        }
        assertTrue(directory.listFiles().orEmpty().isEmpty())

        val id = UUID.randomUUID()
        val staged = stages.write(id, bytes.inputStream()) {}
        assertEquals(bytes.size.toLong(), staged.size)
        assertEquals(Digests.sha256Hex(bytes), staged.sha256)
        assertArrayEquals(bytes, WorkspaceProposalBytes(directory).open(id).use { it.readBytes() })
    }
}
