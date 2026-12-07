package com.deepstudent.features.notes.data

import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.notes.api.CreateNote
import com.deepstudent.features.notes.api.EditNote
import com.deepstudent.features.notes.api.MemoryNote
import com.deepstudent.features.notes.api.MemoryNotes
import com.deepstudent.features.notes.api.NoteDocument
import com.deepstudent.features.notes.api.WriteMemory
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant

/** VFS notes owner: memory queries never broaden beyond the configured memory folder tree. */
internal class SqlNoteMemoryStore(
    private val database: SqlDatabase,
    private val create: (SqlOperations, CreateNote) -> NoteDocument,
    edit: (SqlOperations, EditNote) -> NoteDocument,
    clock: WallClock,
) : MemoryNotes {
    private val dailyLog = SqlNoteDailyLogStore(database, clock, ::ensureMemoryRoot, create, edit)

    @Volatile private var privacyMode: Boolean? = null

    override suspend fun searchMemory(query: String, topK: Int): List<MemoryNote> {
        val searchQuery = query
        require(searchQuery.isNotBlank() && searchQuery.codePointCount(0, searchQuery.length) <= MAX_QUERY_CODE_POINTS)
        require(topK in 1..MAX_RESULTS)
        if (privacyMode == true) return emptyList()
        val active = currentCoroutineContext()
        return database.readSnapshot {
            active.ensureActive()
            if (privacyEnabled()) {
                privacyMode = true
                return@readSnapshot emptyList()
            }
            privacyMode = false
            val root = memoryRoot() ?: return@readSnapshot emptyList()
            val terms = if (searchQuery.codePointCount(0, searchQuery.length) >= MIN_FTS_CODE_POINTS) {
                val quoted = "\"${searchQuery.replace("\"", "\"\"")}\""
                query(
                    """WITH RECURSIVE memory_folders(id) AS (
                        SELECT id FROM folders WHERE id=? AND deleted_at IS NULL
                        UNION ALL SELECT f.id FROM folders f JOIN memory_folders p ON f.parent_id=p.id WHERE f.deleted_at IS NULL
                    )
                    SELECT n.id,n.title,r.data,n.tags,n.updated_at
                    FROM notes_fts JOIN notes n ON n.rowid=notes_fts.rowid
                    JOIN resources r ON r.id=n.resource_id
                    JOIN folder_items fi ON fi.item_id=n.id AND fi.item_type='note' AND fi.deleted_at IS NULL
                    JOIN memory_folders mf ON mf.id=fi.folder_id
                    WHERE notes_fts MATCH ? AND n.deleted_at IS NULL AND r.deleted_at IS NULL
                      AND n.tags NOT LIKE '%"_archived"%'
                    ORDER BY bm25(notes_fts),n.updated_at DESC,n.id LIMIT ?
                    """.trimIndent(),
                    listOf(SqlValue.Text(root), SqlValue.Text(quoted), SqlValue.Integer(topK.toLong())),
                    ::memoryRow,
                )
            } else {
                val escaped = searchQuery.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                query(
                    """WITH RECURSIVE memory_folders(id) AS (
                        SELECT id FROM folders WHERE id=? AND deleted_at IS NULL
                        UNION ALL SELECT f.id FROM folders f JOIN memory_folders p ON f.parent_id=p.id WHERE f.deleted_at IS NULL
                    )
                    SELECT n.id,n.title,r.data,n.tags,n.updated_at
                    FROM notes n JOIN resources r ON r.id=n.resource_id
                    JOIN folder_items fi ON fi.item_id=n.id AND fi.item_type='note' AND fi.deleted_at IS NULL
                    JOIN memory_folders mf ON mf.id=fi.folder_id
                    WHERE n.deleted_at IS NULL AND r.deleted_at IS NULL
                      AND n.tags NOT LIKE '%"_archived"%'
                      AND (n.title LIKE ? ESCAPE '\' OR r.data LIKE ? ESCAPE '\')
                    GROUP BY n.id ORDER BY n.updated_at DESC,n.id LIMIT ?
                    """.trimIndent(),
                    listOf(SqlValue.Text(root), SqlValue.Text("%$escaped%"), SqlValue.Text("%$escaped%"), SqlValue.Integer(topK.toLong())),
                    ::memoryRow,
                )
            }
            active.ensureActive()
            terms
        }
    }

    override suspend fun readMemory(noteId: String): MemoryNote? = database.readSnapshot {
        val root = memoryRoot() ?: return@readSnapshot null
        query(
            """WITH RECURSIVE memory_folders(id) AS (
                SELECT id FROM folders WHERE id=? AND deleted_at IS NULL
                UNION ALL SELECT f.id FROM folders f JOIN memory_folders p ON f.parent_id=p.id WHERE f.deleted_at IS NULL
            )
            SELECT n.id,n.title,r.data,n.tags,n.updated_at
            FROM notes n JOIN resources r ON r.id=n.resource_id
            JOIN folder_items fi ON fi.item_id=n.id AND fi.item_type='note' AND fi.deleted_at IS NULL
            JOIN memory_folders mf ON mf.id=fi.folder_id
            WHERE n.id=? AND n.deleted_at IS NULL AND r.deleted_at IS NULL
              AND n.tags NOT LIKE '%"_archived"%' LIMIT 1
            """.trimIndent(),
            listOf(SqlValue.Text(root), SqlValue.Text(noteId)),
            ::memoryRow,
        ).singleOrNull()
    }

    override suspend fun writeMemory(command: WriteMemory): MemoryNote {
        require(command.idempotencyKey.isNotBlank() && command.idempotencyKey.length <= 200)
        require(command.title.isNotBlank() && command.content.isNotBlank())
        val active = currentCoroutineContext()
        return database.transaction {
            active.ensureActive()
            val prior = query(
                "SELECT note_id FROM memory_write_idempotency WHERE idempotency_key=?",
                listOf(SqlValue.Text(command.idempotencyKey)),
            ) { if (it.isNull(0)) null else it.text(0) }.singleOrNull()
            if (prior != null) {
                val note = findNote(prior, false) ?: noteMissing()
                return@transaction memoryNote(note)
            }
            val root = ensureMemoryRoot(this)
            val note = create(this, CreateNote(command.title, command.content, command.tags, root))
            execute(
                "INSERT INTO memory_write_idempotency(idempotency_key,note_id,event,is_new,confidence,reason,resource_id,downgraded,created_at) VALUES(?,?,'ADD',1,1.0,'android_memory_write',?,0,?)",
                listOf(
                    SqlValue.Text(command.idempotencyKey),
                    SqlValue.Text(note.id),
                    SqlValue.Text(note.resourceId.value),
                    SqlValue.Integer(System.currentTimeMillis()),
                ),
            )
            active.ensureActive()
            memoryNote(note)
        }
    }

    override suspend fun appendMemoryActivity(idempotencyKey: String, entry: String) = dailyLog.append(idempotencyKey, entry)

    override suspend fun isMemoryPrivacyMode(): Boolean = database.readSnapshot { privacyEnabled() }

    override suspend fun setMemoryPrivacyMode(enabled: Boolean) {
        database.transaction {
            val value = if (enabled) "true" else "false"
            execute(
                "INSERT INTO memory_config(key,value,updated_at) VALUES('privacy_mode',?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",
                listOf(SqlValue.Text(value), SqlValue.Text(Instant.now().toString())),
            )
        }
        privacyMode = enabled
    }

    override suspend fun isMemoryAutoExtractEnabled(): Boolean = database.readSnapshot {
        val value = query("SELECT value FROM memory_config WHERE key='auto_extract_frequency' LIMIT 1") { it.text(0) }.singleOrNull()
        value == null || value == "balanced" || value == "aggressive"
    }

    override suspend fun setMemoryAutoExtractEnabled(enabled: Boolean) {
        val value = if (enabled) "balanced" else "off"
        database.transaction {
            execute(
                "INSERT INTO memory_config(key,value,updated_at) VALUES('auto_extract_frequency',?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",
                listOf(SqlValue.Text(value), SqlValue.Text(Instant.now().toString())),
            )
        }
    }

    private fun SqlReadOperations.privacyEnabled(): Boolean = query(
        "SELECT value FROM memory_config WHERE key='privacy_mode' LIMIT 1",
    ) { it.text(0) }.singleOrNull()?.equals("true", ignoreCase = true) == true

    private fun SqlReadOperations.memoryRoot(): String? = query(
        "SELECT value FROM memory_config WHERE key='memory_root_folder_id' LIMIT 1",
    ) { it.text(0) }.singleOrNull()?.takeIf(String::isNotBlank)

    private fun ensureMemoryRoot(tx: SqlOperations): String {
        val configured = tx.query("SELECT value FROM memory_config WHERE key='memory_root_folder_id' LIMIT 1") { it.text(0) }.singleOrNull()
        if (!configured.isNullOrBlank()) {
            val live = tx.query("SELECT id FROM folders WHERE id=? AND deleted_at IS NULL", listOf(SqlValue.Text(configured))) {
                it.text(0)
            }.singleOrNull()
            if (live != null) return live
        }
        val root = newId("fld")
        val now = System.currentTimeMillis()
        tx.execute(
            "INSERT INTO folders(id,parent_id,title,created_at,updated_at) VALUES(?,NULL,'Memory',?,?)",
            listOf(SqlValue.Text(root), SqlValue.Integer(now), SqlValue.Integer(now)),
        )
        tx.execute(
            "INSERT INTO memory_config(key,value,updated_at) VALUES('memory_root_folder_id',?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",
            listOf(SqlValue.Text(root), SqlValue.Text(Instant.ofEpochMilli(now).toString())),
        )
        return root
    }

    private fun memoryRow(row: com.deepstudent.platform.database.SqlRow) = MemoryNote(
        row.text(0),
        row.text(1),
        row.text(2),
        (com.deepstudent.core.common.json.JsonValue.parse(row.text(3)) as com.deepstudent.core.common.json.JsonValue.Array)
            .values.map { (it as com.deepstudent.core.common.json.JsonValue.Text).value },
        row.text(4),
    )

    private fun memoryNote(note: com.deepstudent.features.notes.api.NoteDocument) =
        MemoryNote(note.id, note.title, note.content, note.tags, note.updatedAt)

    private fun memoryNote(note: MemoryNote) = note

    private companion object {
        const val MIN_FTS_CODE_POINTS = 3
        const val MAX_QUERY_CODE_POINTS = 512
        const val MAX_RESULTS = 100
    }
}
