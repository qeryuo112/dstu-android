package com.deepstudent.services.script.data

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptReceiptContent
import com.deepstudent.services.script.backend.ScriptTerminalState
import com.deepstudent.services.script.backend.receiptFactId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

class S321PtcReceiptStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun inlineThresholdCountsPrettyJsonCodePointsAndKeepsTheValue() = runBlocking {
        DatabaseFactory.openLocal(folder.newFile()).use { db ->
            val store = Store(db)
            val short = receipt(JsonValue.text("🧪".repeat(4_094)))
            store.commit(short)
            val inline = store.find()!!.result as? JsonValue.Object
            assertEquals(JsonValue.bool(false), inline?.get("result_materialized"))
            assertEquals(short.result, inline?.get("result"))

            val long = receipt(JsonValue.text("🧪".repeat(4_095)), generation = 2)
            store.commit(long)
            val result = storedObject(store, generation = 2)
            assertEquals(JsonValue.integer(4_097), result["result_chars"])
            assertEquals(JsonValue.text("\"" + "🧪".repeat(2_047)), result["preview"])
            assertNull(result["result"])
        }
    }

    @Test
    fun unicodePagesMatchPrettyJsonAndRejectStaleScopeOrHandleAfterReopen() = runBlocking {
        val file = folder.newFile()
        val chars = "🧪文".repeat(5_000) + "\n\"\\\u0001\uD800"
        val value = JsonValue.obj(
            "z" to JsonValue.Number.raw("9007199254740993"),
            "s" to JsonValue.text(chars),
            "list" to JsonValue.array(listOf(JsonValue.obj("ok" to JsonValue.bool(true)), JsonValue.Null)),
        )
        val expected = "{\n  \"z\": 9007199254740993,\n  \"s\": \"" + "🧪文".repeat(5_000) +
            "\\n\\\"\\\\\\u0001\\ud800\",\n  \"list\": [\n    {\n      \"ok\": true\n    },\n    null\n  ]\n}"
        val bytes = expected.toByteArray(Charsets.UTF_8)
        val hash = Digests.sha256Hex(bytes)
        DatabaseFactory.openLocal(file).use { db ->
            val store = Store(db)
            val initial = receipt(value)
            store.commit(initial)
            store.commit(initial)
            assertEquals(1, store.pendingCount())
            assertEquals(1, countObjects(db))
            val changed = initial.copy(content = initial.content.copy(result = JsonValue.text("文".repeat(5_000))))
            assertTrue(runCatching { store.commit(changed) }.exceptionOrNull() is IllegalStateException)
        }
        DatabaseFactory.openLocal(file).use { db ->
            val store = Store(db)
            val result = storedObject(store)
            val handle = result["object_handle"] as JsonValue.Object
            assertEquals(JsonValue.text("ptc-result:$hash"), handle["id"])
            assertEquals(JsonValue.text(hash), handle["sha256"])
            assertEquals(JsonValue.integer(bytes.size.toLong()), handle["size_bytes"])
            assertEquals(JsonValue.integer(bytes.size.toLong()), result["result_bytes"])
            assertPages(store, handle, expected, hash)
            assertNull(store.readPage(handle, taskId = TaskId.parse("other-task")))
            assertNull(store.readPage(handle, generation = 2))
            assertNull(store.readPage(JsonValue.Object.Builder().putAll(handle).put("size_bytes", bytes.size - 1).build()))
            assertNull(store.readPage(JsonValue.Object.Builder().putAll(handle).put("sha256", "0".repeat(64)).build()))
        }
    }

    @Test
    fun receiptAndBlobRollBackTogetherIfActualSqliteRejectsInsert() = runBlocking {
        val file = folder.newFile()
        DatabaseFactory.openLocal(file).use { db ->
            val store = Store(db)
            db.execute(
                "CREATE TRIGGER reject_s321_blob BEFORE INSERT ON s321_ptc_results " +
                    "BEGIN SELECT RAISE(ABORT, 'fixture write failure'); END",
            )
            // SqlDatabase classifies driver failures internally; the public contract is rollback plus rejection.
            assertNotNull(runCatching { store.commit(receipt(JsonValue.text("a".repeat(5_000)))) }.exceptionOrNull())
        }
        DatabaseFactory.openLocal(file).use { db ->
            val store = Store(db)
            assertNull(store.find())
            assertEquals(0, store.pendingCount())
            assertEquals(0, countObjects(db))
        }
    }

    @Test
    fun cancellationBeforeCommitDiscardsTheBlobButCannotReplaceCommittedSuccess() = runBlocking {
        DatabaseFactory.openLocal(folder.newFile()).use { db ->
            val store = Store(db)
            val raw = receipt(JsonValue.text("a".repeat(5_000)))
            val countAtCancellation = mutableListOf<Int>()
            store.commit(raw, cancelled = { countObjects(db).also(countAtCancellation::add) > 0 })
            assertEquals(listOf(0, 1), countAtCancellation)
            assertEquals(ScriptTerminalState.CANCELLED, store.find()?.state)
            assertNull(store.find()?.result)
            assertEquals(0, countObjects(db))

            val later = receipt(raw.result!!, generation = 2)
            store.commit(later)
            val sealed = store.find(generation = 2)
            store.commit(later, cancelled = { true })
            assertEquals(sealed, store.find(generation = 2))
            assertEquals(ScriptTerminalState.COMPLETED, sealed?.state)
            assertEquals(1, countObjects(db))
        }
    }

    @Test
    fun materializedBytesCannotExceedTheApplicableResultBudget() = runBlocking {
        DatabaseFactory.openLocal(folder.newFile()).use { db ->
            val store = Store(db)
            val value = JsonValue.array(List(3_000) { JsonValue.integer(1) })
            store.commit(receipt(value), maxResultBytes = 7_000)
            assertEquals("RESULT_LIMIT", store.find()?.failure?.kind?.name)
            assertNull(store.find()?.result)
            assertEquals(0, countObjects(db))
        }
    }

    private fun assertPages(store: Store, handle: JsonValue.Object, expected: String, hash: String) {
        val emojiOffset = expected.substringBefore("🧪").toByteArray(Charsets.UTF_8).size.toLong()
        val first = requireNotNull(store.readPage(handle, offset = emojiOffset, limit = 1))
        assertEquals(JsonValue.text("🧪"), first["content"])
        assertEquals(JsonValue.integer(emojiOffset + 4), first["next_offset"])
        assertThrows(IllegalArgumentException::class.java) { store.readPage(handle, offset = emojiOffset + 1) }
        assertThrows(IllegalArgumentException::class.java) { store.readPage(handle, offset = -1) }
        assertThrows(IllegalArgumentException::class.java) { store.readPage(handle, limit = 0) }
        val defaultPage = requireNotNull(store.readPage(handle))
        assertTrue(number(defaultPage, "next_offset") in 8_188L..8_192L)
        val firstClamped = requireNotNull(store.readPage(handle, limit = Int.MAX_VALUE))
        assertTrue(number(firstClamped, "next_offset") in 32_764L..32_768L)
        val final = requireNotNull(store.readPage(handle, offset = number(firstClamped, "next_offset")))
        assertEquals(expected, text(firstClamped, "content") + text(final, "content"))
        assertEquals(JsonValue.text("utf-8"), final["encoding"])
        assertEquals(JsonValue.text(hash), final["sha256"])
        assertEquals(JsonValue.bool(true), final["eof"])
        val total = expected.toByteArray(Charsets.UTF_8).size.toLong()
        val terminal = requireNotNull(store.readPage(handle, offset = Long.MAX_VALUE))
        assertEquals(JsonValue.text(""), terminal["content"])
        assertEquals(JsonValue.integer(total), terminal["total_size"])
        assertEquals(JsonValue.integer(total), terminal["offset"])
        assertEquals(JsonValue.integer(total), terminal["next_offset"])
        assertEquals(JsonValue.bool(true), terminal["eof"])
        assertEquals(JsonValue.text(hash), terminal["sha256"])
    }

    @Test
    fun corruptBytesOrLengthAreNotReadableWithAOnceValidHandle() = runBlocking {
        DatabaseFactory.openLocal(folder.newFile()).use { db ->
            val store = Store(db)
            val original = JsonValue.text("a".repeat(5_000))
            store.commit(receipt(original))
            val handle = storedObject(store)["object_handle"] as JsonValue.Object
            assertNotNull(store.readPage(handle))
            val replacements = listOf("\"${"b".repeat(5_000)}\"", "\"short\"")
            for (replacement in replacements) {
                db.execute("UPDATE s321_ptc_results SET payload = ?", listOf(SqlValue.Blob(replacement.toByteArray())))
                assertNull(store.readPage(handle))
            }
        }
    }

    private suspend fun storedObject(store: Store, generation: Long = 1): JsonValue.Object {
        val result = (store.find(generation = generation)?.result as? JsonValue.Object) ?: JsonValue.Object.EMPTY
        assertEquals(JsonValue.bool(true), result["result_materialized"])
        return result
    }

    private fun countObjects(db: SqlDatabase): Int = db.query("SELECT COUNT(*) FROM s321_ptc_results") { it.long(0).toInt() }.single()

    private fun number(page: JsonValue.Object, key: String): Long = (page[key] as JsonValue.Number).asLongOrNull()!!
    private fun text(page: JsonValue.Object, key: String): String = (page[key] as JsonValue.Text).value

    private fun receipt(result: JsonValue, generation: Long = 1): ScriptReceipt = ScriptReceipt(
        receiptFactId(TASK_ID, generation),
        TASK_ID,
        generation,
        ScriptTerminalState.COMPLETED,
        "ptc:completed:0:synthetic",
        Instant.parse("2026-11-17T00:00:00Z"),
        ScriptReceiptContent(result, emptyList(), null, 2, 0),
    )

    private class Store(database: SqlDatabase) {
        private val store = SqlS321PtcReceiptStore(database)
        fun commit(receipt: ScriptReceipt, maxResultBytes: Int = 256 * 1024, cancelled: () -> Boolean = { false }) =
            store.commit(receipt, maxResultBytes, cancelled)

        suspend fun find(generation: Long = 1) = store.findReceipt(TASK_ID, generation)
        suspend fun pendingCount() = store.pending("s321-consumer", 10).size
        fun readPage(
            handle: JsonValue.Object,
            offset: Long = 0,
            limit: Int? = null,
            taskId: TaskId = TASK_ID,
            generation: Long = 1,
        ): JsonValue.Object? = if (limit == null) {
            store.readPage(taskId, generation, handle, offset)
        } else {
            store.readPage(taskId, generation, handle, offset, limit)
        }
    }

    private companion object {
        val TASK_ID = TaskId.parse("s321-task")
    }
}
