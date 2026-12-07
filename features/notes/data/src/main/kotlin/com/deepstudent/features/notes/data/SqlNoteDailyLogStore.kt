package com.deepstudent.features.notes.data

import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.notes.api.CreateNote
import com.deepstudent.features.notes.api.EditNote
import com.deepstudent.features.notes.api.NoteDocument
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class SqlNoteDailyLogStore(
    private val database: SqlDatabase,
    private val clock: WallClock,
    private val ensureMemoryRoot: (SqlOperations) -> String,
    private val create: (SqlOperations, CreateNote) -> NoteDocument,
    private val edit: (SqlOperations, EditNote) -> NoteDocument,
) {
    suspend fun append(idempotencyKey: String, entry: String) {
        require(idempotencyKey.isNotBlank() && idempotencyKey.length <= 200)
        require(entry.isNotBlank())
        val context = currentCoroutineContext()
        database.transaction {
            context.ensureActive()
            val recorded = query(
                "SELECT 1 FROM memory_write_idempotency WHERE idempotency_key=?",
                listOf(text(idempotencyKey)),
            ) { it.long(0) }.isNotEmpty()
            if (recorded) return@transaction

            val now = clock.now()
            val local = now.atZone(ZoneId.systemDefault())
            val folder = dailyLogFolder(ensureMemoryRoot(this), now.toEpochMilli())
            val result = appendForDay(local.toLocalDate().toString(), folder, formatLine(local.format(LOCAL_TIME), entry))
            saveReceipt(idempotencyKey, result, now.toEpochMilli())
            context.ensureActive()
        }
    }

    private fun SqlOperations.dailyLogFolder(root: String, nowMillis: Long): String {
        val existing = query(
            "SELECT id FROM folders WHERE parent_id=? AND title=? AND deleted_at IS NULL ORDER BY id LIMIT 1",
            listOf(text(root), text(FOLDER_TITLE)),
        ) { it.text(0) }.singleOrNull()
        if (existing != null) return existing
        val id = newId("fld")
        execute(
            "INSERT INTO folders(id,parent_id,title,created_at,updated_at) VALUES(?,?,?,?,?)",
            listOf(text(id), text(root), text(FOLDER_TITLE), SqlValue.Integer(nowMillis), SqlValue.Integer(nowMillis)),
        )
        return id
    }

    private fun SqlOperations.appendForDay(date: String, folder: String, line: String): AppendResult {
        val title = "__daily_log_${date}__"
        val id = query(
            """SELECT n.id FROM notes n JOIN folder_items fi ON fi.item_id=n.id AND fi.item_type='note'
                WHERE n.title=? AND fi.folder_id=? AND n.deleted_at IS NULL AND fi.deleted_at IS NULL
                ORDER BY n.id LIMIT 1
            """.trimIndent(),
            listOf(text(title), text(folder)),
        ) { it.text(0) }.singleOrNull()
        if (id == null) {
            val tags = listOf("daily_log", "_daily_log_date:$date", "_type:study", "_purpose:systemic")
            return AppendResult(create(this, CreateNote(title, line, tags, folder)), Event.ADD)
        }
        val old = findNote(id, false) ?: noteMissing()
        val lines = old.content.lineSequence().filterNot(String::isBlank).toList()
        val body = entryBody(line)
        if (lines.any { entryBody(it) == body }) return AppendResult(old, Event.NOOP)
        val command = EditNote(id, old.updatedAt, old.title, appendWithinLimit(lines, line), old.tags)
        return AppendResult(edit(this, command), Event.APPEND)
    }

    private fun SqlOperations.saveReceipt(key: String, result: AppendResult, nowMillis: Long) {
        execute(
            """INSERT INTO memory_write_idempotency(idempotency_key,note_id,event,is_new,confidence,reason,resource_id,downgraded,created_at)
                VALUES(?,?,?,?,1.0,'android_memory_activity',?,0,?)
            """.trimIndent(),
            listOf(
                text(key),
                text(result.note.id),
                text(result.event.name),
                SqlValue.Integer(if (result.event == Event.ADD) 1 else 0),
                nullable(result.note.resourceId.value.takeUnless { result.event == Event.NOOP }),
                SqlValue.Integer(nowMillis),
            ),
        )
    }

    private data class AppendResult(val note: NoteDocument, val event: Event)
    private enum class Event { ADD, APPEND, NOOP }

    private companion object {
        const val FOLDER_TITLE = "学习日志"
        const val MAX_CODE_POINTS = 4_000
        val LOCAL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

        fun formatLine(time: String, entry: String): String {
            val prefix = "- [$time] "
            val body = entry.trim().replace('\r', ' ').replace('\n', ' ')
            val count = minOf(body.codePointCount(0, body.length), MAX_CODE_POINTS - prefix.length)
            return prefix + body.substring(0, body.offsetByCodePoints(0, count))
        }

        fun entryBody(line: String): String {
            val trimmed = line.trimStart()
            val end = if (trimmed.startsWith("- [")) trimmed.indexOf("] ", startIndex = 3) else -1
            return if (end < 0) trimmed.trimEnd() else trimmed.substring(end + 2).trim()
        }

        fun appendWithinLimit(lines: List<String>, line: String): String {
            var remaining = MAX_CODE_POINTS - line.codePointCount(0, line.length)
            var start = lines.size
            while (start > 0) {
                val preceding = lines[start - 1]
                remaining -= preceding.codePointCount(0, preceding.length) + 1
                if (remaining < 0) break
                start--
            }
            return (lines.subList(start, lines.size) + line).joinToString("\n")
        }
    }
}
