package com.deepstudent.features.workflow.data.automation

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationAgent
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationOptions
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.backend.schedule.AutomationCalendar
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

class SqlAutomationStoreTest {
    private val root = Files.createTempDirectory("s325-automation").toFile()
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
    fun createSurvivesReopenWithRawColumnsAndChineseNamedWeekly() = runBlocking {
        val draft = AutomationDraft(
            name = "  复习 提醒  ",
            schedule = AutomationSchedule(
                AutomationScheduleKind.WEEKLY,
                time = "09:00",
                weekdays = listOf(5, 3, 1),
                timezone = "Asia/Shanghai",
            ),
            prompt = "该复习了",
            enabled = true,
            action = AutomationAction.AGENT_TURN,
            agent = AutomationAgent(
                prompt = " 请总结 ",
                sessionMode = AutomationSessionMode.NAMED,
                modelId = "model-a",
            ),
            options = AutomationOptions(
                catchUp = AutomationCatchUp.CATCH_UP_ALL,
                maxRetries = 1,
                retryBackoffSeconds = 120,
                timeoutSeconds = 300,
            ),
            sourceSessionId = "sess_source",
        )

        val id = open().use { db ->
            val created = SqlAutomationStore({ db }, { zone }).create(draft, now)
            assertTrue(created.id.startsWith("auto_"))
            assertEquals(1L, created.version)
            assertEquals(now, created.timing.createdAt)
            assertEquals(now, created.timing.updatedAt)
            assertNull(created.timing.lastRunAt)
            assertEquals(Instant.parse("2026-12-09T01:00:00Z"), created.timing.nextRunAt)
            assertNull(created.agentSessionId)
            assertEquals("复习 提醒", created.draft.name)
            assertEquals("请总结", created.draft.agent?.prompt)

            val row = db.query(
                """SELECT name,schedule_json,prompt,enabled,created_at,updated_at,source_session_id,
                last_run_at,next_run_at,action_type,heartbeat,agent_prompt,session_mode,model_id,
                agent_session_id,catch_up_policy,max_retries,retry_backoff_seconds,timeout_seconds,
                trusted_profile_json,version FROM automation_definitions WHERE id=?""",
                listOf(SqlValue.Text(created.id)),
            ) {
                listOf(
                    it.text(0), it.text(1), it.text(2), it.long(3), it.text(4), it.text(5), it.text(6),
                    if (it.isNull(7)) null else it.text(7), if (it.isNull(8)) null else it.text(8),
                    it.text(9), it.long(10), if (it.isNull(11)) null else it.text(11),
                    if (it.isNull(12)) null else it.text(12), if (it.isNull(13)) null else it.text(13),
                    if (it.isNull(14)) null else it.text(14), it.text(15), it.long(16), it.long(17),
                    it.long(18), if (it.isNull(19)) null else it.text(19), it.long(20),
                )
            }.single()
            assertEquals("复习 提醒", row[0])
            assertEquals(
                """{"kind":"weekly","time":"09:00","weekday":1,"weekdays":[1,3,5],"timezone":"Asia/Shanghai"}""",
                row[1],
            )
            assertEquals("该复习了", row[2])
            assertEquals(1L, row[3])
            assertEquals("2026-12-07T02:00:00+00:00", row[4])
            assertEquals("2026-12-07T02:00:00+00:00", row[5])
            assertEquals("sess_source", row[6])
            assertNull(row[7])
            assertEquals("2026-12-09T01:00:00+00:00", row[8])
            assertEquals("agent_turn", row[9])
            assertEquals(0L, row[10])
            assertEquals("请总结", row[11])
            assertEquals("named", row[12])
            assertEquals("model-a", row[13])
            assertNull(row[14])
            assertEquals("catch_up_all", row[15])
            assertEquals(1L, row[16])
            assertEquals(120L, row[17])
            assertEquals(300L, row[18])
            assertNull(row[19])
            assertEquals(1L, row[20])
            created.id
        }

        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val listed = store.list()
            assertEquals(1, listed.size)
            assertEquals(id, listed.single().id)
            val loaded = store.get(id)!!
            assertEquals(id, loaded.id)
            assertEquals(1L, loaded.version)
            assertEquals("复习 提醒", loaded.draft.name)
            assertEquals("该复习了", loaded.draft.prompt)
            assertEquals(AutomationAction.AGENT_TURN, loaded.draft.action)
            assertEquals(listOf(1, 3, 5), loaded.draft.schedule.weekdays)
            assertEquals(1, loaded.draft.schedule.weekday)
            assertEquals("Asia/Shanghai", loaded.draft.schedule.timezone)
            assertEquals(AutomationCatchUp.CATCH_UP_ALL, loaded.draft.options.catchUp)
            assertEquals("sess_source", loaded.draft.sourceSessionId)
            assertNull(loaded.agentSessionId)
        }
    }

    @Test
    fun desktopScheduleAndTrustedProfileRawTextSurviveUnrelatedEdits() = runBlocking {
        val rawProfile = """{"schemaVersion":1,"profileHash":"abc","allowedTools":[],"runtimeRoots":[],""" +
            """"shellCommandPrefixes":[],"networkDomains":[],"maxToolRounds":3,"timeoutSeconds":120,""" +
            """"maxOutputBytes":1048576,"rollbackRequired":true,"futureField":{"x":1}}"""
        open().use { db ->
            insertRaw(
                db,
                id = "auto_desktop",
                scheduleJson = """{"kind":"daily","time":"08:30","timezone":"Asia/Shanghai"}""",
                trustedProfileJson = rawProfile,
                agentSessionId = "sess_fixed",
            )
            val store = SqlAutomationStore({ db }, { zone })
            val loaded = store.get("auto_desktop")!!
            assertEquals("desktop", loaded.draft.name)
            assertEquals("Asia/Shanghai", loaded.draft.schedule.timezone)
            assertEquals(rawProfile, loaded.draft.agent?.trustedProfileJson)
            assertEquals("sess_fixed", loaded.agentSessionId)

            val renamed = loaded.draft.copy(name = "桌面导入")
            val updated = store.update("auto_desktop", 1L, renamed, now.plusSeconds(60))
            assertEquals(2L, updated.version)
            assertEquals("桌面导入", updated.draft.name)
            assertEquals(rawProfile, updated.draft.agent?.trustedProfileJson)
            assertEquals("sess_fixed", updated.agentSessionId)

            val rescheduled = updated.draft.copy(schedule = loaded.draft.schedule.copy(time = "09:15"))
            val second = store.update("auto_desktop", 2L, rescheduled, now.plusSeconds(120))
            assertEquals(3L, second.version)
            assertEquals(rawProfile, second.draft.agent?.trustedProfileJson)
            assertEquals("sess_fixed", second.agentSessionId)

            val replaced = second.draft.copy(
                agent = second.draft.agent?.copy(trustedProfileJson = """{"schemaVersion":2}"""),
            )
            val rejected = try {
                store.update("auto_desktop", 3L, replaced, now.plusSeconds(180))
                null
            } catch (failure: DstuException) {
                failure.error.code
            }
            assertEquals("AUTOMATION_PROFILE_READ_ONLY", rejected)
            assertEquals(3L, store.get("auto_desktop")!!.version)
            assertEquals(rawProfile, store.get("auto_desktop")!!.draft.agent?.trustedProfileJson)

            val notify = second.draft.copy(action = AutomationAction.NOTIFY, agent = null)
            val fourth = store.update("auto_desktop", 3L, notify, now.plusSeconds(240))
            assertNull(fourth.draft.agent)
            assertNull(fourth.agentSessionId)
            val raw = db.query(
                "SELECT trusted_profile_json,agent_session_id,action_type FROM automation_definitions WHERE id=?",
                listOf(SqlValue.Text("auto_desktop")),
            ) { Triple(if (it.isNull(0)) null else it.text(0), if (it.isNull(1)) null else it.text(1), it.text(2)) }.single()
            assertEquals(Triple(null, null, "notify"), raw)
        }
    }

    @Test
    fun versionAboveTwoToThe53IsExactForReadsAndOcc() = runBlocking {
        open().use { db ->
            insertRaw(db, id = "auto_big", scheduleJson = """{"kind":"daily","time":"08:30"}""", version = 9007199254740993L)
            val store = SqlAutomationStore({ db }, { zone })
            val loaded = store.get("auto_big")!!
            assertEquals(9007199254740993L, loaded.version)

            val conflict = assertThrowsDstu {
                runBlocking { store.update("auto_big", 9007199254740992L, loaded.draft, now) }
            }
            assertEquals("AUTOMATION_VERSION_CONFLICT", conflict)

            val updated = store.update("auto_big", 9007199254740993L, loaded.draft.copy(prompt = "新提示"), now)
            assertEquals(9007199254740994L, updated.version)

            val staleEnable = assertThrowsDstu {
                runBlocking { store.setEnabled("auto_big", 9007199254740993L, false, now) }
            }
            assertEquals("AUTOMATION_VERSION_CONFLICT", staleEnable)
        }
    }

    @Test
    fun disableCancelsQueuedAndRetryingAndReportsRunningWithoutTouchingIt() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(dailyDraft(), now)
            insertRun(db, "run_queued", created.id, "queued", 1)
            insertRun(db, "run_running", created.id, "running", 1)
            insertRun(db, "run_retrying", created.id, "retrying", 1)
            insertRun(db, "run_success", created.id, "success", 1)

            val toggle = store.setEnabled(created.id, 1L, false, now.plusSeconds(30))
            assertEquals(false, toggle.definition.draft.enabled)
            assertEquals(2L, toggle.definition.version)
            assertNull(toggle.definition.timing.nextRunAt)
            assertEquals(listOf("run_running"), toggle.runningRunIds)

            val statuses = db.query(
                "SELECT id,status,finished_at,next_attempt_at FROM automation_runs ORDER BY id",
                emptyList(),
            ) {
                listOf(it.text(0), it.text(1), if (it.isNull(2)) null else it.text(2), if (it.isNull(3)) null else it.text(3))
            }.associate { it[0] to it.drop(1) }
            assertEquals(listOf("cancelled", "2026-12-07T02:00:30+00:00", null), statuses["run_queued"])
            assertEquals(listOf("running", null, null), statuses["run_running"])
            assertEquals(listOf("cancelled", "2026-12-07T02:00:30+00:00", null), statuses["run_retrying"])
            assertEquals(listOf("success", null, null), statuses["run_success"])

            val second = assertThrowsDstu {
                runBlocking { store.setEnabled(created.id, 1L, true, now) }
            }
            assertEquals("AUTOMATION_VERSION_CONFLICT", second)

            val enabled = store.setEnabled(created.id, 2L, true, now.plusSeconds(60))
            assertEquals(true, enabled.definition.draft.enabled)
            assertEquals(3L, enabled.definition.version)
            assertEquals(Instant.parse("2026-12-08T01:00:00Z"), enabled.definition.timing.nextRunAt)
        }
    }

    @Test
    fun deleteRejectsActiveRunAndCascadesFinishedHistory() = runBlocking {
        open().use { db ->
            val store = SqlAutomationStore({ db }, { zone })
            val created = store.create(dailyDraft(), now)
            insertRun(db, "run_running", created.id, "running", 1)
            val blocked = assertThrowsDstu {
                runBlocking { store.delete(created.id, 1L, now) }
            }
            assertEquals("AUTOMATION_DELETE_ACTIVE", blocked)
            assertEquals(1L, store.get(created.id)!!.version)

            db.execute(
                "UPDATE automation_runs SET status='success', finished_at=? WHERE id=?",
                listOf(SqlValue.Text("2026-12-07T03:00:00+00:00"), SqlValue.Text("run_running")),
            )
            store.delete(created.id, 1L, now)
            assertNull(store.get(created.id))
            assertEquals(0L, count(db, "automation_runs"))
        }
    }

    @Test
    fun createStopsAtTwentyDefinitionsInTheSameTransaction() = runBlocking {
        open().use { db ->
            repeat(20) { index ->
                insertRaw(db, id = "auto_seed_$index", scheduleJson = """{"kind":"daily","time":"08:30"}""")
            }
            val failure = assertThrowsDstu {
                runBlocking { SqlAutomationStore({ db }, { zone }).create(dailyDraft(), now) }
            }
            assertEquals("AUTOMATION_LIMIT_REACHED", failure)
            assertEquals(20L, count(db, "automation_definitions"))
        }
    }

    @Test
    fun automationTablesHaveNoSharedCaptureTriggers() = runBlocking {
        open().use { db ->
            val triggers = db.query(
                """SELECT name FROM sqlite_master WHERE type='trigger'
                AND tbl_name IN ('automation_definitions','automation_runs')""",
                emptyList(),
            ) { it.text(0) }
            assertEquals(emptyList<String>(), triggers)
        }
    }

    @Test
    fun scheduleCodecMatchesFrozenSerdeShapes() {
        assertEquals(
            """{"kind":"daily","time":"09:00"}""",
            AutomationScheduleCodec.encode(AutomationSchedule(AutomationScheduleKind.DAILY, time = "09:00")),
        )
        assertEquals(
            """{"kind":"weekly","time":"09:00","weekday":1,"weekdays":[1,3,5],"timezone":"Asia/Shanghai"}""",
            AutomationScheduleCodec.encode(
                AutomationSchedule(
                    AutomationScheduleKind.WEEKLY,
                    time = "09:00",
                    weekday = 1,
                    weekdays = listOf(1, 3, 5),
                    timezone = "Asia/Shanghai",
                ),
            ),
        )
        assertEquals(
            """{"kind":"monthly","time":"09:00","day_of_month":31}""",
            AutomationScheduleCodec.encode(
                AutomationSchedule(AutomationScheduleKind.MONTHLY, time = "09:00", dayOfMonth = 31),
            ),
        )

        val enumMap = AutomationScheduleCodec.decode("""{"kind":{"weekly":null},"weekdays":[0,6]}""")
        assertEquals(AutomationScheduleKind.WEEKLY, enumMap.kind)
        assertEquals(listOf(0, 6), enumMap.weekdays)
        assertEquals("", enumMap.time)

        val tuple = AutomationScheduleCodec.decode("""["interval","",null,null,null,30,null,null]""")
        assertEquals(AutomationScheduleKind.INTERVAL, tuple.kind)
        assertEquals(30, tuple.intervalMinutes)

        val shortTuple = AutomationScheduleCodec.decode("""["daily","",null]""")
        assertEquals(AutomationScheduleKind.DAILY, shortTuple.kind)
        assertNull(shortTuple.weekday)

        val legacyU8 = AutomationScheduleCodec.decode("""{"kind":"daily","weekday":255}""")
        assertEquals(255, legacyU8.weekday)

        val unknownFields = AutomationScheduleCodec.decode("""{"kind":"daily","extra":{"x":[1,null]},"weekday":2}""")
        assertEquals(2, unknownFields.weekday)

        for (bad in listOf(
            """{"kind":"DAILY"}""",
            """{"kind":"daily","weekday":"2"}""",
            """{"kind":"daily","day_of_month":256}""",
            """{"kind":"daily","time":null}""",
            """{"kind":"weekly","weekdays":2}""",
            """{"kind":"interval","interval_minutes":4294967296}""",
            """["daily"]""",
            """["daily","",null,null,null,null,null,null,1]""",
        )) {
            val failure = assertThrowsDstu { AutomationScheduleCodec.decode(bad) }
            assertEquals("AUTOMATION_SCHEDULE_INVALID", failure)
        }

        val legacySchedule = AutomationScheduleCodec.decode("""{"kind":"daily","weekday":255}""")
        val validation = assertThrowsDstu { AutomationCalendar.validate(legacySchedule, now, zone) }
        assertEquals("AUTOMATION_SCHEDULE_INVALID", validation)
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
        version: Long = 1,
    ) {
        db.execute(
            """INSERT INTO automation_definitions(
            id,name,schedule_json,prompt,enabled,created_at,updated_at,source_session_id,last_run_at,next_run_at,
            action_type,heartbeat,agent_prompt,session_mode,model_id,agent_session_id,catch_up_policy,
            max_retries,retry_backoff_seconds,timeout_seconds,trusted_profile_json,version)
            VALUES(?,?,?,?,1,?,?,?,NULL,NULL,'agent_turn',0,'请总结','named','model-a',?, 'run_once',2,60,600,?,?)""",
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
                SqlValue.Integer(version),
            ),
        )
    }

    private fun insertRun(db: SqlDatabase, runId: String, automationId: String, status: String, attempt: Int) {
        db.execute(
            """INSERT INTO automation_runs(id,automation_id,dedupe_key,trigger_type,scheduled_for,status,
            attempt,max_attempts,next_attempt_at,created_at,updated_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
            listOf(
                SqlValue.Text(runId),
                SqlValue.Text(automationId),
                SqlValue.Text("schedule:$automationId:$runId"),
                SqlValue.Text("schedule"),
                SqlValue.Text("2026-12-07T01:00:00+00:00"),
                SqlValue.Text(status),
                SqlValue.Integer(attempt.toLong()),
                SqlValue.Integer(3L),
                if (status == "retrying") SqlValue.Text("2026-12-07T01:01:00+00:00") else SqlValue.Null,
                SqlValue.Text("2026-12-07T01:00:00+00:00"),
                SqlValue.Text("2026-12-07T01:00:00+00:00"),
            ),
        )
    }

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
}
