package com.deepstudent.features.notes.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.notes.api.CreateNote
import com.deepstudent.features.notes.api.WriteMemory
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

class SqlNoteMemoryStoreTest {
    private val root = Files.createTempDirectory("s324-memory-notes").toFile()
    private val dbFile = root.resolve("vfs.db")
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val clock = WallClock { Instant.parse("2026-12-06T00:00:00Z") }

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun memoryWriteReadFtsShortQueryAndRestartUseRealLockedVfs() = runBlocking {
        val firstId: String
        DatabaseFactory.openShared(dbFile, SharedDatabase.VFS, migrations).use { db ->
            val notes = repository(db)
            val written = notes.writeMemory(WriteMemory("write-s324-1", "学习计划", "准备 Kotlin Android context compiler 测试。"))
            firstId = written.id
            assertEquals(written, notes.writeMemory(WriteMemory("write-s324-1", "ignored", "ignored")))
            assertEquals(written, notes.readMemory(written.id))
            assertEquals(listOf(written.id), notes.searchMemory("context compiler").map { it.id })
            assertEquals(listOf(written.id), notes.searchMemory("Kotlin").map { it.id })
            assertEquals(listOf(written.id), notes.searchMemory("学习").map { it.id })
            assertEquals(
                1L,
                db.query("SELECT COUNT(*) FROM memory_write_idempotency WHERE idempotency_key=?", listOf(text("write-s324-1"))) {
                    it.long(0)
                }.single(),
            )
            assertEquals(1L, db.query("SELECT COUNT(*) FROM notes WHERE id=?", listOf(text(written.id))) { it.long(0) }.single())
        }
        DatabaseFactory.openShared(dbFile, SharedDatabase.VFS, migrations).use { db ->
            val notes = repository(db)
            assertEquals(firstId, notes.readMemory(firstId)?.id)
            assertEquals(listOf(firstId), notes.searchMemory("Android", 3).map { it.id })
        }
    }

    @Test fun excludesOutsideRootArchivedAndSoftDeletedNotes() = runBlocking {
        DatabaseFactory.openShared(dbFile, SharedDatabase.VFS, migrations).use { db ->
            val repository = SqlNoteRepository(db, testWriter(), clock)
            val included = repository.writeMemory(WriteMemory("include", "active", "needle-amber"))
            val archived = repository.writeMemory(WriteMemory("archived", "old", "needle-amber", listOf("_archived")))
            val outside = repository.create(CreateNote("outside", "needle-amber"))
            val deleted = repository.writeMemory(WriteMemory("deleted", "gone", "needle-amber"))
            repository.delete(deleted.id)
            assertEquals(listOf(included.id), repository.searchMemory("needle-amber").map { it.id })
            assertNull(repository.readMemory(archived.id))
            assertNull(repository.readMemory(outside.id))
            assertNull(repository.readMemory(deleted.id))
        }
    }

    @Test fun privacyModeSkipsTheSearchDatabaseRead() = runBlocking {
        DatabaseFactory.openShared(dbFile, SharedDatabase.VFS, migrations).use { raw ->
            val counted = CountingDatabase(raw)
            val notes = repository(counted)
            notes.setMemoryPrivacyMode(true)
            counted.queryCount = 0
            assertTrue(notes.searchMemory("private phrase").isEmpty())
            assertEquals(0, counted.queryCount)
        }
    }

    @Test fun resourceFailureRollsBackMemoryNoteAndIdempotencyReceipt() = runBlocking {
        DatabaseFactory.openShared(dbFile, SharedDatabase.VFS, migrations).use { db ->
            val broken = NoteResourceWriter { tx, value ->
                testWriter().put(tx, value)
                error("injected resource failure")
            }
            val notes = SqlNoteRepository(db, broken, clock)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { notes.writeMemory(WriteMemory("failure", "title", "body")) }
            }
            assertEquals(0L, db.query("SELECT COUNT(*) FROM notes") { it.long(0) }.single())
            assertEquals(0L, db.query("SELECT COUNT(*) FROM memory_write_idempotency") { it.long(0) }.single())
            assertEquals(0L, db.query("SELECT COUNT(*) FROM folders WHERE title='Memory'") { it.long(0) }.single())
        }
    }

    @Test fun concurrentActivitiesShareOneDailyLogAndRetainTheLatestLinesWithinTheCodePointLimit(): Unit = runBlocking {
        val morning = localClock("2026-12-06T09:08")
        DatabaseFactory.openShared(dbFile, SharedDatabase.VFS, migrations).use { firstDb ->
            DatabaseFactory.openShared(dbFile, SharedDatabase.VFS, migrations).use { secondDb ->
                val first = repository(firstDb, morning)
                val second = repository(secondDb, morning)
                val start = CyclicBarrier(2)
                val a = async(Dispatchers.IO) {
                    start.await(5, TimeUnit.SECONDS)
                    first.appendMemoryActivity("activity-a", " activity\r\nfirst ")
                }
                val b = async(Dispatchers.IO) {
                    start.await(5, TimeUnit.SECONDS)
                    second.appendMemoryActivity("activity-b", "activity second")
                }
                a.await()
                b.await()
                val log = first.list(includeDeleted = false).single()
                assertEquals("__daily_log_2026-12-06__", log.title)
                assertEquals(1L, firstDb.dailyLogFolderCount())
                val lines = log.content.lines()
                assertEquals(2, lines.size)
                assertEquals(setOf("- [09:08] activity  first", "- [09:08] activity second"), lines.toSet())
                assertEquals(2L, firstDb.logRevisionCount(log.id))
                val later = repository(secondDb, localClock("2026-12-06T10:09"))
                later.appendMemoryActivity("activity-same-body", "activity  first")
                val duplicate = checkNotNull(later.get(log.id, includeDeleted = false))
                assertEquals(log.content, duplicate.content)
                assertEquals(log.resourceId, duplicate.resourceId)
                assertEquals(log.updatedAt, duplicate.updatedAt)
                assertEquals(2L, secondDb.logRevisionCount(log.id))

                val oldest = "oldest " + "🧠".repeat(1_983)
                val kept = "kept " + "🧠".repeat(1_984)
                val latest = "latest " + "🧠".repeat(1_983)
                first.appendMemoryActivity("synthetic-old", oldest)
                first.appendMemoryActivity("synthetic-kept", kept)
                second.appendMemoryActivity("synthetic-latest", latest)
                val content = checkNotNull(first.get(log.id, includeDeleted = false)).content
                assertEquals(listOf("- [09:08] $kept", "- [09:08] $latest"), content.lines())
                assertEquals(4_000, content.codePointCount(0, content.length))
            }
        }
    }

    private fun localClock(local: String) = WallClock { LocalDateTime.parse(local).atZone(ZoneId.systemDefault()).toInstant() }

    private fun SqlDatabase.dailyLogFolderCount() = query(
        """SELECT COUNT(*) FROM folders WHERE title='学习日志' AND deleted_at IS NULL
            AND parent_id=(SELECT value FROM memory_config WHERE key='memory_root_folder_id')
        """.trimIndent(),
    ) { it.long(0) }.single()

    private fun SqlDatabase.logRevisionCount(noteId: String) = query(
        "SELECT COUNT(*) FROM note_document_revisions WHERE note_id=?",
        listOf(text(noteId)),
    ) { it.long(0) }.single()

    private fun repository(db: SqlDatabase, wallClock: WallClock = clock) = SqlNoteRepository(db, testWriter(), wallClock)

    private fun testWriter() = NoteResourceWriter { tx, value ->
        tx.execute(
            """INSERT INTO resources(id,hash,type,source_id,source_table,storage_mode,data,created_at,updated_at)
                VALUES(?,?,'note',?,'notes','inline',?,?,?)
            """.trimIndent(),
            listOf(
                text(value.resourceId),
                text(Digests.sha256HexUtf8("${value.noteId}:${value.content}")),
                text(value.noteId),
                text(value.content),
                SqlValue.Integer(value.nowMillis),
                SqlValue.Integer(value.nowMillis),
            ),
        )
        value.resourceId
    }

    private class CountingDatabase(private val delegate: SqlDatabase) : SqlDatabase by delegate {
        var queryCount: Int = 0
        override fun <T> query(sql: String, args: List<SqlValue>, map: (SqlRow) -> T): List<T> {
            queryCount++
            return delegate.query(sql, args, map)
        }
        override fun <T> readSnapshot(block: SqlReadOperations.() -> T): T = delegate.readSnapshot {
            val owner = this
            block(object : SqlReadOperations {
                override fun <R> query(sql: String, args: List<SqlValue>, map: (SqlRow) -> R): List<R> {
                    queryCount++
                    return owner.query(sql, args, map)
                }
            })
        }
        override fun <T> transaction(block: SqlOperations.() -> T): T = delegate.transaction(block)
    }
}
