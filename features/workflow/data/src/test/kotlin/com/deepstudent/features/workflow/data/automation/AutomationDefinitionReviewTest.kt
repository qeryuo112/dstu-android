package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationAgent
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

class AutomationDefinitionReviewTest {
    private val root = Files.createTempDirectory("s325-def-review").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = Instant.parse("2026-12-07T02:00:00Z")

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun unnormalizedInvalidSchedulesAreRejectedBeforeAnyWrite() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val disabledMidnight = dailyDraft().copy(
                enabled = false,
                schedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = "24:00"),
            )
            assertEquals("AUTOMATION_SCHEDULE_INVALID", assertThrowsDstu { runBlocking { store.create(disabledMidnight, now) } })

            val duplicateWeekly = dailyDraft().copy(
                enabled = true,
                schedule = AutomationSchedule(
                    AutomationScheduleKind.WEEKLY,
                    time = "09:00",
                    weekdays = listOf(1, 1),
                ),
            )
            assertEquals("AUTOMATION_SCHEDULE_INVALID", assertThrowsDstu { runBlocking { store.create(duplicateWeekly, now) } })
            assertEquals(0L, count(db, "automation_definitions"))

            insertRaw(db, id = "auto_disabled", scheduleJson = """{"kind":"daily","time":"09:00"}""")
            val before = definitionRow(db, "auto_disabled")
            val invalidEdit = dailyDraft().copy(
                name = "改坏的计划",
                enabled = false,
                schedule = AutomationSchedule(
                    AutomationScheduleKind.WEEKLY,
                    time = "09:00",
                    weekdays = listOf(1, 1),
                ),
            )
            assertEquals(
                "AUTOMATION_SCHEDULE_INVALID",
                assertThrowsDstu { runBlocking { store.update("auto_disabled", 1L, invalidEdit, now) } },
            )
            assertEquals(before, definitionRow(db, "auto_disabled"))
        }
    }

    @Test
    fun updateCannotFlipEnabledAndLeavesEnabledPlanIntact() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(dailyDraft(), now)
            val before = definitionRow(db, created.id)

            assertEquals(
                "AUTOMATION_USE_ENABLE_COMMAND",
                assertThrowsDstu { runBlocking { store.update(created.id, 1L, created.draft.copy(enabled = false), now) } },
            )
            assertEquals(before, definitionRow(db, created.id))

            assertEquals(
                "AUTOMATION_VERSION_CONFLICT",
                assertThrowsDstu { runBlocking { store.update(created.id, 999L, created.draft.copy(enabled = false), now) } },
            )
            assertEquals(before, definitionRow(db, created.id))

            val renamed = store.update(created.id, 1L, created.draft.copy(name = "改名"), now)
            assertEquals(2L, renamed.version)
            assertTrue(renamed.draft.enabled)
            assertEquals(Instant.parse(before.nextRunAt!!), renamed.timing.nextRunAt)
        }
    }

    @Test
    fun androidCannotAuthorTrustedProfileAndNullMeansNoChange() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val profile = """{"schemaVersion":1,"profileHash":"abc","allowedTools":["builtin-workspace_file_read"]}"""
            val createProfile = dailyDraft().copy(
                action = AutomationAction.AGENT_TURN,
                agent = AutomationAgent(prompt = "总结", trustedProfileJson = profile),
            )
            assertEquals(
                "AUTOMATION_PROFILE_READ_ONLY",
                assertThrowsDstu { runBlocking { store.create(createProfile, now) } },
            )
            assertEquals(0L, count(db, "automation_definitions"))

            val imported = """{"schemaVersion":1,"profileHash":"def","allowedTools":[]}"""
            insertRaw(
                db,
                id = "auto_imported",
                scheduleJson = """{"kind":"daily","time":"09:00"}""",
                trustedProfileJson = imported,
                agentSessionId = "sess_fixed",
            )
            val importedBefore = definitionRow(db, "auto_imported")

            val loaded = store.get("auto_imported")!!
            val renamed = store.update("auto_imported", 1L, loaded.draft.copy(name = "改名"), now)
            assertEquals(2L, renamed.version)
            assertEquals(imported, renamed.draft.agent?.trustedProfileJson)
            assertEquals("sess_fixed", renamed.agentSessionId)

            val changedProfile = renamed.draft.copy(
                agent = renamed.draft.agent?.copy(trustedProfileJson = """{"schemaVersion":2}"""),
            )
            assertEquals(
                "AUTOMATION_PROFILE_READ_ONLY",
                assertThrowsDstu { runBlocking { store.update("auto_imported", 2L, changedProfile, now) } },
            )
            assertEquals(imported, store.get("auto_imported")!!.draft.agent?.trustedProfileJson)
            assertEquals(2L, store.get("auto_imported")!!.version)

            val notify = renamed.draft.copy(action = AutomationAction.NOTIFY, agent = null)
            val cleared = store.update("auto_imported", 2L, notify, now)
            assertNull(cleared.draft.agent)
            assertNull(cleared.agentSessionId)
            assertNull(cleared.draft.agent?.trustedProfileJson)

            val restore = cleared.draft.copy(
                action = AutomationAction.AGENT_TURN,
                agent = AutomationAgent(trustedProfileJson = imported),
            )
            assertEquals(
                "AUTOMATION_PROFILE_READ_ONLY",
                assertThrowsDstu { runBlocking { store.update("auto_imported", 3L, restore, now) } },
            )
            assertNull(definitionRow(db, "auto_imported").trustedProfileJson)
            assertEquals("notify", definitionRow(db, "auto_imported").actionType)
            assertEquals(importedBefore.nextRunAt, definitionRow(db, "auto_imported").nextRunAt)

            val notifyWithProfile = dailyDraft().copy(
                action = AutomationAction.NOTIFY,
                agent = AutomationAgent(trustedProfileJson = profile),
            )
            assertEquals(
                "AUTOMATION_PROFILE_READ_ONLY",
                assertThrowsDstu { runBlocking { store.create(notifyWithProfile, now) } },
            )
        }
    }

    @Test
    fun importedProfileSurvivesUnrelatedEditByteForByte() = runBlocking {
        open().use { db ->
            val imported = " { \"schemaVersion\" : 1, \"profileHash\" : \"raw\" } "
            insertRaw(
                db,
                id = "auto_raw",
                scheduleJson = """{"kind":"daily","time":"09:00"}""",
                trustedProfileJson = imported,
            )
            val store = SqlAutomationStore({ db }, { zone })
            val loaded = store.get("auto_raw")!!
            assertEquals(imported, loaded.draft.agent?.trustedProfileJson)
            store.update("auto_raw", 1L, loaded.draft.copy(name = "只改名"), now)
            assertEquals(imported, definitionRow(db, "auto_raw").trustedProfileJson)
        }
    }

    private fun dailyDraft(): AutomationDraft = AutomationDraft(
        name = "每日提醒",
        schedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = "09:00"),
        prompt = "该复习了",
        enabled = true,
        action = AutomationAction.NOTIFY,
    )

    private fun open(): SqlDatabase = DatabaseFactory.openShared(root.resolve("mistakes.db"), SharedDatabase.MISTAKES, migrations)

    private fun insertRaw(
        db: SqlDatabase,
        id: String,
        scheduleJson: String,
        trustedProfileJson: String? = null,
        agentSessionId: String? = null,
    ) {
        db.execute(
            """INSERT INTO automation_definitions(
            id,name,schedule_json,prompt,enabled,created_at,updated_at,source_session_id,last_run_at,next_run_at,
            action_type,heartbeat,agent_prompt,session_mode,model_id,agent_session_id,catch_up_policy,
            max_retries,retry_backoff_seconds,timeout_seconds,trusted_profile_json,version)
            VALUES(?,?,?,?,0,?,?,?,NULL,NULL,'agent_turn',0,'请总结','named','model-a',?, 'run_once',2,60,600,?,1)""",
            listOf(
                SqlValue.Text(id),
                SqlValue.Text("desktop"),
                SqlValue.Text(scheduleJson),
                SqlValue.Text("desktop prompt"),
                SqlValue.Text("2026-12-01T00:00:00+00:00"),
                SqlValue.Text("2026-12-01T00:00:00+00:00"),
                SqlValue.Text("sess_source"),
                agentSessionId?.let { SqlValue.Text(it) } ?: SqlValue.Null,
                trustedProfileJson?.let { SqlValue.Text(it) } ?: SqlValue.Null,
            ),
        )
    }

    private fun definitionRow(db: SqlDatabase, id: String): RowSnapshot = db.query(
        """SELECT name,schedule_json,enabled,version,next_run_at,trusted_profile_json,agent_session_id,action_type
            FROM automation_definitions WHERE id=?""",
        listOf(SqlValue.Text(id)),
    ) {
        RowSnapshot(
            it.text(0),
            it.text(1),
            it.long(2),
            it.long(3),
            if (it.isNull(4)) null else it.text(4),
            if (it.isNull(5)) null else it.text(5),
            if (it.isNull(6)) null else it.text(6),
            it.text(7),
        )
    }.single()

    private fun count(db: SqlDatabase, table: String): Long = db.query("SELECT COUNT(*) FROM $table", emptyList()) { it.long(0) }.single()

    private fun assertThrowsDstu(block: () -> Unit): String {
        try {
            block()
        } catch (failure: DstuException) {
            return failure.error.code
        }
        fail("expected DstuException")
        error("unreachable")
    }

    private data class RowSnapshot(
        val name: String,
        val scheduleJson: String,
        val enabled: Long,
        val version: Long,
        val nextRunAt: String?,
        val trustedProfileJson: String?,
        val agentSessionId: String?,
        val actionType: String,
    )
}
