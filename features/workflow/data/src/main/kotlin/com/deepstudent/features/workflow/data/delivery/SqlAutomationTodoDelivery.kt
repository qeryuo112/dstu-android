package com.deepstudent.features.workflow.data.delivery

import com.deepstudent.features.workflow.data.automation.AutomationTimestamps
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlValue
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

class SqlAutomationTodoDelivery(private val database: () -> SqlDatabase) {
    fun deliver(runId: String, name: String, prompt: String, now: Instant, zone: ZoneId): Boolean {
        require(runId.isNotBlank()) { "runId must not be blank" }
        val title = name.trim()
        if (title.isEmpty()) return false
        val description = prompt.trim().ifEmpty { null }
        val timestamp = AutomationTimestamps.format(now)
        val reminder = REMINDER.format(now.atZone(zone))
        val db = database()
        return db.transaction {
            if (hasReceipt(runId)) return@transaction true
            val inboxId = ensureDefaultInbox(timestamp)
            val itemId = "ti_" + opaqueId()
            val sort = nextSort(inboxId)
            execute(
                "INSERT INTO todo_items(id,todo_list_id,title,description,status,priority,due_date,due_time,reminder," +
                    "tags_json,sort_order,parent_id,repeat_json,attachments_json,created_at,updated_at) " +
                    "VALUES(?,?,?,?,'pending','none',NULL,NULL,?,'[]',?,NULL,NULL,'[]',?,?)",
                listOf(
                    SqlValue.Text(itemId),
                    SqlValue.Text(inboxId),
                    SqlValue.Text(title),
                    description?.let { SqlValue.Text(it) } ?: SqlValue.Null,
                    SqlValue.Text(reminder),
                    SqlValue.Integer(sort),
                    SqlValue.Text(timestamp),
                    SqlValue.Text(timestamp),
                ),
            )
            execute(
                "UPDATE todo_lists SET updated_at=?,local_version=COALESCE(local_version,0)+1 WHERE id=?",
                listOf(SqlValue.Text(timestamp), SqlValue.Text(inboxId)),
            )
            execute(
                "INSERT INTO automation_todo_deliveries(run_id,todo_item_id,created_at) VALUES(?,?,?)",
                listOf(SqlValue.Text(runId), SqlValue.Text(itemId), SqlValue.Text(timestamp)),
            )
            true
        }
    }

    private fun SqlOperations.hasReceipt(runId: String): Boolean =
        query("SELECT todo_item_id FROM automation_todo_deliveries WHERE run_id=?", listOf(SqlValue.Text(runId))) { it.text(0) }
            .isNotEmpty()

    private fun SqlOperations.ensureDefaultInbox(timestamp: String): String {
        val existing = query(
            "SELECT id FROM todo_lists WHERE is_default=1 AND deleted_at IS NULL ORDER BY created_at ASC,id ASC",
            emptyList(),
        ) { it.text(0) }.firstOrNull()
        if (existing != null) return existing
        val id = "tl_" + opaqueId()
        execute(
            "INSERT INTO todo_lists(id,title,description,icon,color,sort_order,is_default,is_favorite,created_at,updated_at) " +
                "VALUES(?,?,NULL,'inbox',NULL,0,1,0,?,?)",
            listOf(SqlValue.Text(id), SqlValue.Text(INBOX_TITLE), SqlValue.Text(timestamp), SqlValue.Text(timestamp)),
        )
        return id
    }

    private fun SqlOperations.nextSort(listId: String): Long = query(
        "SELECT COALESCE(MAX(sort_order), -1) FROM todo_items WHERE todo_list_id=? AND parent_id IS NULL AND deleted_at IS NULL",
        listOf(SqlValue.Text(listId)),
    ) { it.long(0) }.single() + 1L

    private fun opaqueId(): String = UUID.nameUUIDFromBytes(randomBytes()).toString().replace("-", "").take(10)

    private fun randomBytes(): ByteArray = ByteArray(16).also { SECURE_RANDOM.nextBytes(it) }

    private companion object {
        const val INBOX_TITLE = "收件箱"
        val REMINDER: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm")
        val SECURE_RANDOM = SecureRandom()
    }
}
