package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.MainChatModelPolicy
import com.deepstudent.app.scheduling.automation.AutomationWakeupPort
import com.deepstudent.app.scheduling.automation.MainAutomationActions
import com.deepstudent.app.scheduling.automation.MainAutomationSchedules
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.workflow.api.AutomationAgent
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.features.workflow.api.AutomationSessionMode
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.backend.TiktokenTokenizer
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList

/** Synthetic clocks; the only controllable wall clock used by these host tests. */
internal class S325Clock(start: Instant) : WallClock {
    @Volatile var now: Instant = start

    override fun now(): Instant = now
}

internal class RecordingWakeups : AutomationWakeupPort {
    val enqueued = CopyOnWriteArrayList<Pair<ScheduleId, Instant>>()
    val cancelled = CopyOnWriteArrayList<ScheduleId>()

    override suspend fun enqueue(id: ScheduleId, occurrence: OccurrenceNo, at: Instant) {
        enqueued += id to at
    }

    override suspend fun cancelAll(id: ScheduleId) {
        cancelled += id
    }
}

/**
 * Host composition of the real MISTAKES file database, the real scheduler, the real notify action
 * and the real definition-bound agent actors. The chat agent is what the product would bind.
 */
internal class S325AutomationHost(
    private val root: File,
    val clock: S325Clock,
    val zone: ZoneId,
    models: MainAutomationModels,
    agent: MainAutomationAgent,
    private val scope: kotlinx.coroutines.CoroutineScope,
    /** Whether the OS notification channel accepts a delivery; a refusal must leave the receipt pending. */
    private val notificationAccepted: () -> Boolean = { true },
) {
    val mistakes: SqlDatabase = DatabaseFactory.openShared(
        File(root, "mistakes.db"),
        SharedDatabase.MISTAKES,
        MigrationSource { path ->
            val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
                .first { File(it, "config/schema/final-lock.json").isFile }
            project.resolve(path).readBytes()
        },
    )
    val vfs: SqlDatabase = DatabaseFactory.openLocal(File(root, "vfs.db"))
    val wakeups = RecordingWakeups()
    val shown = CopyOnWriteArrayList<String>()
    val actors = MainAutomationActors.bind(models, agent)

    val schedules: MainAutomationSchedules = MainAutomationSchedules(
        store = SqlAutomationStore({ mistakes }, { zone }),
        wake = wakeups,
        actions = MainAutomationActions(
            vfs = { vfs },
            logger = NoopLogger,
            agentAction = actors.actions,
            notification = { fire, dispatch ->
                if (notificationAccepted()) {
                    shown += "${fire.scheduleId.value}|${dispatch.title}|${dispatch.body}"
                    true
                } else {
                    false
                }
            },
        ),
        clock = clock,
        zone = { zone },
        owner = OWNER,
        scope = scope,
    )

    fun request(id: String, slot: Instant): ScheduledWorkRequest =
        ScheduledWorkRequest(schedules.scheduleId(id), OccurrenceNo.positive(slot.toEpochMilli()))

    /** Closes the databases only; the owning test decides when its scratch directory is removed. */
    fun close() {
        mistakes.close()
        vfs.close()
    }

    fun deleteRoot() {
        root.deleteRecursively()
    }

    private companion object {
        const val OWNER = "main:s325-agent"
    }
}

internal fun s325AutomationModels(file: File): MainAutomationModels = MainAutomationModels(
    file,
    ProviderConfigResolver(),
    MainChatModelPolicy(FrozenModelCapabilityDirectory(), TiktokenTokenizer()),
)

internal fun s325ModelDraft() = AutomationModelDraft(
    profileId = "cfg_goal",
    endpoint = "https://s323.example.test/v1",
    modelId = "gpt-5.6",
    window = 32_000,
    auth = AutomationModelAuth("custom", "openai_chat_completions", "none"),
)

/** A named ONCE agent turn at China 09:05 on the fixture day. */
internal fun s325AgentDraft(
    prompt: String,
    agentPrompt: String?,
    sessionMode: AutomationSessionMode = AutomationSessionMode.NAMED,
    heartbeat: Boolean = false,
): AutomationDraft = AutomationDraft(
    name = "合成 Agent 计划",
    schedule = AutomationSchedule(
        AutomationScheduleKind.ONCE,
        time = "09:05",
        date = S325_DAY,
        timezone = CHINA_ZONE,
    ),
    prompt = prompt,
    enabled = true,
    action = com.deepstudent.features.workflow.api.AutomationAction.AGENT_TURN,
    agent = AutomationAgent(prompt = agentPrompt, sessionMode = sessionMode, heartbeat = heartbeat),
    options = com.deepstudent.features.workflow.api.AutomationOptions(),
)

internal const val S325_DAY = "2026-12-09"
internal const val CHINA_ZONE = "Asia/Shanghai"

internal fun s325DueInstant(): Instant = ZonedDateTime.of(2026, 12, 9, 9, 5, 0, 0, ZoneId.of(CHINA_ZONE)).toInstant()
