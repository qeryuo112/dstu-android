package com.deepstudent.app.workspace

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.MainActivity
import com.deepstudent.app.automationSchedules
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationCatchUp
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.platform.background.scheduling.RuntimeWorkScheduler
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * Real Activity path for the automation section: the form saves a durable ONCE plan, the same owner
 * registers one real WorkManager item, disabling cancels that exact work item, and an already opened
 * empty history polls a run started behind it. Only the isolated dev package with synthetic data.
 */
class S325AutomationWorkspaceDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 180_000)
    fun savesAndDisablesNotifyFromSchedulesPanel() = runBlocking {
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        if (Build.VERSION.SDK_INT >= 33) {
            // The panel may post a terminal receipt; grant only to this isolated dev package.
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        val app = context.applicationContext as DstuApplication
        val schedules = app.automationSchedules()
        val scheduler = RuntimeWorkScheduler(context)
        val zone = ZoneId.systemDefault()
        val due = dueMinute(zone)
        val name = "自动化 ${System.nanoTime() % 1_000_000}"
        val scenario = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java))
        try {
            openSchedules()
            createOnceScript(scenario, name, due, zone)

            // The durable definition is read from the same owner the panel uses, not from the UI text.
            val created = awaitDefinition(schedules, name)
            assertEquals("v1 after the first save", 1L, created.version)
            assertTrue("the saved ONCE plan is enabled", created.draft.enabled)
            assertEquals(AutomationAction.NOTIFY, created.draft.action)
            assertEquals(AutomationScheduleKind.ONCE, created.draft.schedule.kind)
            assertEquals(zone.id, created.draft.schedule.timezone)
            assertEquals(AutomationCatchUp.SKIP, created.draft.options.catchUp)
            assertEquals("the saved minute is the real slot", due.toInstant(), created.timing.nextRunAt)

            // The same owner registered exactly one live WorkManager item for this definition's id.
            val scheduleId = schedules.scheduleId(created.id)
            val registered = awaitSnapshot(scheduler, scheduleId) { rows -> rows.count { !it.state.isFinished } == 1 }
            val active = registered.single { !it.state.isFinished }
            assertFalse("the registered wake must be live", active.state.isFinished)

            compose.onNodeWithTag("automation-disable-$name").performScrollTo().performClick()
            awaitTag("automation-enable-$name")

            val disabled = awaitDefinition(schedules, name)
            assertEquals("disabling is its own versioned action", 2L, disabled.version)
            assertEquals(created.id, disabled.id)
            assertFalse("the definition is disabled", disabled.draft.enabled)
            assertNull("a disabled plan holds no slot", disabled.timing.nextRunAt)
            assertEquals("no run may exist yet", 0, schedules.listRuns(created.id).size)

            val cancelled = awaitSnapshot(scheduler, scheduleId) { rows ->
                rows.any { it.workId == active.workId && it.state == WorkInfo.State.CANCELLED } &&
                    rows.none { !it.state.isFinished }
            }
            assertTrue(
                "the very UUID registered by the save must be cancelled",
                cancelled.any { it.workId == active.workId && it.state == WorkInfo.State.CANCELLED },
            )

            scenario.recreate()
            compose.waitForIdle()
            openSchedules()
            awaitTag("automation-row-$name")
            compose.onNodeWithTag("automation-row-$name").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("automation-enable-$name").performScrollTo().assertIsDisplayed()

            // The recreated Activity shows the same durable version; nothing was rewritten by recreating.
            assertEquals(2L, awaitDefinition(schedules, name).version)

            // Open the real history first: the empty state is what the next run has to appear in.
            compose.onNodeWithTag("automation-history-$name").performScrollTo().performClick()
            awaitTag("automation-runs-empty-$name")

            // Only a fixture input: the formal owner starts the disabled notify definition once.
            val runId = schedules.startNow(created.id, 2L)
            assertTrue("the owner hands back a real run id", runId.isNotBlank())
            val runs = awaitRuns(schedules, created.id) { rows -> rows.any { it.id == runId } }
            assertTrue("the started run is durable for this definition", runs.any { it.id == runId })

            // The already opened history must poll the new run id in without a reopen or a manual refresh.
            awaitTag("automation-run-status-$runId")
            compose.onNodeWithTag("automation-run-status-$runId").performScrollTo().assertIsDisplayed()
            // Closing history observes only; the task keeps its own lifecycle.
            compose.onNodeWithTag("automation-history-$name").performScrollTo().performClick()
            assertTrue("the run survives closing the panel", schedules.listRuns(created.id).any { it.id == runId })
        } finally {
            runCatching { awaitDefinitionOrNull(schedules, name)?.let { schedules.delete(it.id, it.version) } }
            scenario.close()
        }
    }

    /** ONCE + synthetic name/prompt + a future minute in the system zone + the SKIP late policy. */
    private fun createOnceScript(scenario: ActivityScenario<MainActivity>, name: String, due: java.time.ZonedDateTime, zone: ZoneId) {
        compose.onNodeWithTag("automation-new").performScrollTo().performClick()
        compose.onNodeWithTag("automation-field-name").performScrollTo().performTextReplacement(name)
        compose.onNodeWithTag("automation-field-prompt").performScrollTo().performTextReplacement("合成的自动化提醒")
        compose.onNodeWithTag("automation-schedule-kind-once").performScrollTo().performClick()
        compose.onNodeWithTag("automation-field-time").performScrollTo()
            .performTextReplacement(String.format(java.util.Locale.ROOT, "%02d:%02d", due.hour, due.minute))
        compose.onNodeWithTag("automation-field-date").performScrollTo().performTextReplacement(due.toLocalDate().toString())
        compose.onNodeWithTag("automation-field-timezone").performScrollTo().performTextReplacement(zone.id)
        compose.onNodeWithTag("automation-catchup-skip").performScrollTo().performClick()
        compose.onNodeWithTag("automation-save").performScrollTo().performClick()
        awaitTag("automation-row-$name")
        compose.onNodeWithTag("automation-row-$name").performScrollTo().assertIsDisplayed()
    }

    /** The next whole minute far enough ahead that the form's own slot calculation accepts it. */
    private fun dueMinute(zone: ZoneId): java.time.ZonedDateTime = java.time.ZonedDateTime.now(zone)
        .withSecond(0)
        .withNano(0)
        .plusMinutes(8)

    private fun openSchedules() {
        awaitTag("workspace-open-schedules")
        compose.onNodeWithTag("workspace-open-schedules").performScrollTo().performClick()
        awaitTag("automation-new")
    }

    private suspend fun awaitDefinition(schedules: com.deepstudent.app.scheduling.automation.MainAutomationSchedules, name: String) =
        withTimeout(30_000) {
            while (true) {
                schedules.list().firstOrNull { it.draft.name == name }?.let { return@withTimeout it }
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    private suspend fun awaitDefinitionOrNull(schedules: com.deepstudent.app.scheduling.automation.MainAutomationSchedules, name: String) =
        schedules.list().firstOrNull { it.draft.name == name }

    private suspend fun awaitRuns(
        schedules: com.deepstudent.app.scheduling.automation.MainAutomationSchedules,
        id: String,
        matches: (List<AutomationRun>) -> Boolean,
    ): List<AutomationRun> = withTimeout(60_000) {
        while (true) {
            val runs = schedules.listRuns(id)
            if (matches(runs)) return@withTimeout runs
            delay(100)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private suspend fun awaitSnapshot(
        scheduler: RuntimeWorkScheduler,
        scheduleId: ScheduleId,
        matches: (List<ScheduledWorkSnapshot>) -> Boolean,
    ): List<ScheduledWorkSnapshot> = withTimeoutOrNull(30_000) {
        var rows = scheduler.snapshot(scheduleId)
        while (!matches(rows)) {
            delay(50)
            rows = scheduler.snapshot(scheduleId)
        }
        rows
    } ?: error("Timed out waiting for WorkManager state of ${scheduleId.value}")

    private fun awaitTag(tag: String) = compose.waitUntil(30_000) {
        compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
}
