package com.deepstudent.features.workflow.data.delivery

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

class SqlAutomationTodoDeliveryTest {
    private val root = Files.createTempDirectory("s325-todo-delivery").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-12-08T01:05:00Z")

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun sameRunDeliversExactlyOnceAcrossReopenAndReusesExistingInbox() {
        open().use { db ->
            seedInbox(db, "tl_existing")
            val delivery = SqlAutomationTodoDelivery { db }
            assertTrue(delivery.deliver("run_a", " 复习提醒 ", " 该复习了 ", now, zone))
            assertTrue(delivery.deliver("run_a", "复习提醒", "该复习了", now, zone))
        }
        open().use { db ->
            assertTrue(SqlAutomationTodoDelivery { db }.deliver("run_a", "复习提醒", "该复习了", now.plusSeconds(30), zone))
            assertEquals(1L, count(db, "todo_items"))
            assertEquals(1L, count(db, "automation_todo_deliveries"))
            assertEquals(1L, count(db, "todo_lists"))
            val item = db.query(
                "SELECT todo_list_id,title,description,status,priority,due_date,due_time,reminder,tags_json," +
                    "sort_order,parent_id,attachments_json FROM todo_items",
                emptyList(),
            ) {
                listOf(
                    it.text(0), it.text(1), it.text(2), it.text(3), it.text(4),
                    if (it.isNull(5)) null else it.text(5),
                    if (it.isNull(6)) null else it.text(6),
                    it.text(7), it.text(8), it.long(9),
                    if (it.isNull(10)) null else it.text(10),
                    it.text(11),
                )
            }.single()
            assertEquals("tl_existing", item[0])
            assertEquals("复习提醒", item[1])
            assertEquals("该复习了", item[2])
            assertEquals("pending", item[3])
            assertEquals("none", item[4])
            assertEquals(null, item[5])
            assertEquals(null, item[6])
            assertEquals("2026-12-08T09:05", item[7])
            assertEquals("[]", item[8])
            assertEquals(0L, item[9])
            assertEquals(null, item[10])
            assertEquals("[]", item[11])
            val listVersion = db.query(
                "SELECT local_version FROM todo_lists WHERE id=?",
                listOf(SqlValue.Text("tl_existing")),
            ) { it.long(0) }.single()
            assertEquals(1L, listVersion)
        }
    }

    @Test
    fun createsDefaultInboxWhenNoneExistsWithNextSortOrder() {
        open().use { db ->
            val delivery = SqlAutomationTodoDelivery { db }
            assertTrue(delivery.deliver("run_b", "提醒", "正文", now, zone))
            assertTrue(delivery.deliver("run_c", "提醒二", "正文", now, zone))
            val inbox = db.query(
                "SELECT id,title,icon,is_default FROM todo_lists",
                emptyList(),
            ) { InboxRow(it.text(0), it.text(1), it.text(2), it.long(3)) }.single()
            assertTrue(inbox.id.startsWith("tl_"))
            assertEquals("收件箱", inbox.title)
            assertEquals("inbox", inbox.icon)
            assertEquals(1L, inbox.isDefault)
            val sorts = db.query("SELECT sort_order FROM todo_items ORDER BY sort_order", emptyList()) { it.long(0) }
            assertEquals(listOf(0L, 1L), sorts)
        }
    }

    @Test
    fun receiptFailureRollsBackTheItem() {
        open().use { db ->
            db.execute(
                "CREATE TRIGGER boom_receipt BEFORE INSERT ON automation_todo_deliveries " +
                    "BEGIN SELECT RAISE(ABORT, 'fixture'); END",
            )
            val failure = try {
                SqlAutomationTodoDelivery { db }.deliver("run_d", "提醒", "正文", now, zone)
                null
            } catch (error: RuntimeException) {
                error
            }
            assertTrue("expected rollback failure, got $failure", failure != null)
            assertEquals(0L, count(db, "todo_items"))
            assertEquals(0L, count(db, "automation_todo_deliveries"))
            assertTrue(failure !is DstuException)
        }
    }

    private data class InboxRow(val id: String, val title: String, val icon: String, val isDefault: Long)

    private fun seedInbox(db: SqlDatabase, id: String) {
        db.execute(
            "INSERT INTO todo_lists(id,title,icon,sort_order,is_default,is_favorite,created_at,updated_at) " +
                "VALUES(?,?,?,0,1,0,?,?)",
            listOf(
                SqlValue.Text(id),
                SqlValue.Text("收件箱"),
                SqlValue.Text("inbox"),
                SqlValue.Text("2026-11-01T00:00:00+00:00"),
                SqlValue.Text("2026-11-01T00:00:00+00:00"),
            ),
        )
    }

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("vfs.db"), SharedDatabase.VFS, migrations)

    private fun count(db: SqlDatabase, table: String): Long = db.query("SELECT COUNT(*) FROM $table", emptyList()) { it.long(0) }.single()
}
