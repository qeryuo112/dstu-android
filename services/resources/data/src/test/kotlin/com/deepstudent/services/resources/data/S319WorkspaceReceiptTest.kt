package com.deepstudent.services.resources.data

import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.api.WorkspaceFileIds
import com.deepstudent.services.resources.api.WorkspaceFileWrite
import com.deepstudent.services.resources.api.workspaceVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class S319WorkspaceReceiptTest {
    @get:Rule val folder = TemporaryFolder()
    private val id = WorkspaceFileIds.create()
    private val original = "human-v1".toByteArray()
    private val proposal = ByteArray(1024 * 1024 + 19) { (it % 71).toByte() }

    @Test fun receiptFailureRollsBackWorkspaceBytesRowsAndChangeLog(): Unit = runBlocking {
        database().use { db ->
            val repository = repository(db)
            val first = repository.write(request(original), original.inputStream())
            val resourceCount = resources(db)
            assertThrows(IOException::class.java) {
                runBlocking {
                    repository.writeWithWorkspaceReceipt(request(proposal, first), proposal.inputStream()) { written ->
                        saveReceipt(written)
                        throw IOException("synthetic receipt failure")
                    }
                }
            }
            assertEquals("workspace version must roll back with the receipt", first, repository.stat(id))
            assertArrayEquals(original, read(repository))
            assertEquals(listOf("INSERT"), changes(db))
            assertEquals(resourceCount, resources(db))
            assertEquals(emptyList<String>(), receipts(db))
            assertEquals(emptyList<File>(), folder.root.resolve("blobs").walkTopDown().filter { it.extension == "bin" }.toList())
        }
        database().use { db -> assertArrayEquals(original, read(repository(db))) }
    }

    @Test fun sameHashPersistsReceiptWithoutAnExtraFileChange(): Unit = runBlocking {
        database().use { db ->
            val repository = repository(db)
            val first = repository.write(request(original), original.inputStream())
            val written = repository.writeWithWorkspaceReceipt(request(original, first), original.inputStream()) { saveReceipt(it) }
            assertEquals(first, written)
            assertEquals(listOf("INSERT"), changes(db))
        }
        database().use { db -> assertEquals(listOf(com.deepstudent.core.common.id.Digests.sha256Hex(original)), receipts(db)) }
    }

    @Test fun cancellationBeforeCommitRollsBackButCleanupFailureAfterCommitDoesNotMisreport(): Unit = runBlocking {
        database().use { db ->
            val repository = repository(db)
            val first = repository.write(request(original), original.inputStream())
            val before = repository(db, ResourceCut.BEFORE_COMMIT)
            assertThrows(CancellationException::class.java) {
                runBlocking {
                    before.writeWithWorkspaceReceipt(request(proposal, first), proposal.inputStream()) { saveReceipt(it) }
                }
            }
            assertEquals(emptyList<String>(), receipts(db))
            assertEquals(listOf("INSERT"), changes(db))
            assertArrayEquals(original, read(repository))

            val after = repository(db, ResourceCut.AFTER_COMMIT_CLEANUP)
            val committed = after.writeWithWorkspaceReceipt(request(proposal, first), proposal.inputStream()) { saveReceipt(it) }
            assertEquals(listOf(committed.sha256), receipts(db))
            assertEquals(listOf("INSERT", "UPDATE"), changes(db))
            assertArrayEquals(proposal, read(repository))
        }
    }

    private fun repository(db: SqlDatabase, failAt: ResourceCut? = null): SqlAttachmentRepository = SqlAttachmentRepository(
        db,
        folder.root.resolve("blobs"),
        SystemWallClock,
        ResourceFaults { cut, _ -> if (cut == failAt) throw CancellationException("synthetic cancellation") },
        AvailableSpace.REAL,
    )

    private fun database(): SqlDatabase {
        val repo = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
            .first { it.resolve("config/schema/final-lock.json").isFile }
        return DatabaseFactory.openShared(
            folder.root.resolve("vfs.db"),
            SharedDatabase.VFS,
            MigrationSource {
                repo.resolve(it).readBytes()
            },
        )
            .also { it.execute("CREATE TABLE IF NOT EXISTS __android_s319_test_receipts(sha TEXT NOT NULL)") }
    }

    private fun com.deepstudent.platform.database.SqlOperations.saveReceipt(written: AttachmentMetadata) {
        execute("INSERT INTO __android_s319_test_receipts(sha) VALUES (?)", listOf(text(written.sha256)))
    }

    private fun changes(db: SqlDatabase) = db.query(
        "SELECT operation FROM __change_log WHERE table_name='files' AND record_id=? ORDER BY id",
        listOf(text(id)),
    ) { it.text(0) }

    private fun receipts(db: SqlDatabase) = db.query("SELECT sha FROM __android_s319_test_receipts") { it.text(0) }
    private fun resources(db: SqlDatabase) = db.query("SELECT count(*) FROM resources") { it.long(0) }.single()

    private suspend fun read(repository: SqlAttachmentRepository): ByteArray = ByteArrayOutputStream().also {
        checkNotNull(repository.read(id, it))
    }.toByteArray()

    private fun request(bytes: ByteArray, expected: AttachmentMetadata? = null) = WorkspaceFileWrite(
        id,
        StreamAttachmentRequest("synthetic.txt", "text/plain", bytes.size.toLong()),
        expected?.workspaceVersion(),
    )
}
