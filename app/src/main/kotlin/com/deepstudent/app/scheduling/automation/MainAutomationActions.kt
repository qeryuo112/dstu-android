package com.deepstudent.app.scheduling.automation

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationClaim
import com.deepstudent.features.workflow.api.AutomationDelivery
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.data.delivery.SqlAutomationTodoDelivery
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ReminderDispatch
import com.deepstudent.platform.background.scheduling.ReminderFire
import com.deepstudent.platform.background.scheduling.RuntimeReminderScheduler
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Sink for one notification; production uses the reminder notification channel. */
fun interface AutomationNotificationSink {
    fun show(fire: ReminderFire, dispatch: ReminderDispatch): Boolean
}

/**
 * Delivers a claimed automation run to the notification bar and the VFS default inbox. A channel is
 * skipped only when the run already carries its marker; either side missing keeps the run retryable.
 */
class MainAutomationActions(
    private val vfs: () -> SqlDatabase,
    private val logger: Logger,
    private val agentAction: AutomationActionPort,
    private val notification: AutomationNotificationSink,
) : AutomationActionPort {
    constructor(
        reminders: RuntimeReminderScheduler,
        vfs: () -> SqlDatabase,
        logger: Logger,
        agentAction: AutomationActionPort,
    ) : this(vfs, logger, agentAction, AutomationNotificationSink { fire, dispatch -> reminders.show(fire, dispatch) })
    override suspend fun perform(claim: AutomationClaim): AutomationActionOutcome = when (claim.definition.draft.action) {
        AutomationAction.AGENT_TURN -> agentAction.perform(claim)
        AutomationAction.NOTIFY -> deliverNotify(claim)
    }

    /** Only the agent turn is version-bound; a notify definition keeps its existing behavior. */
    override suspend fun admitted(definition: com.deepstudent.features.workflow.api.AutomationDefinition): Boolean =
        when (definition.draft.action) {
            AutomationAction.AGENT_TURN -> agentAction.admitted(definition)
            AutomationAction.NOTIFY -> true
        }

    private suspend fun deliverNotify(claim: AutomationClaim): AutomationActionOutcome {
        val markers = LinkedHashSet(claim.run.delivery.markers)
        val draft = claim.definition.draft
        val started = System.nanoTime()
        if (NOTIFICATION !in markers) {
            val shown = withContext(Dispatchers.IO) {
                notification.show(reminderFor(claim), ReminderDispatch(draft.name, draft.prompt))
            }
            if (shown) markers += NOTIFICATION
            log("notification", claim, if (shown) "delivered" else "undelivered", started)
        }
        if (TODO !in markers) {
            val delivered = withContext(Dispatchers.IO) {
                SqlAutomationTodoDelivery(vfs).deliver(
                    claim.run.id,
                    draft.name,
                    draft.prompt,
                    SystemWallClock.now(),
                    ZoneId.systemDefault(),
                )
            }
            if (delivered) markers += TODO
            log("todo", claim, if (delivered) "delivered" else "undelivered", started)
        }
        val missing = listOf(NOTIFICATION, TODO).filter { it !in markers }
        return if (missing.isEmpty()) {
            AutomationActionOutcome(
                AutomationRunStatus.SUCCESS,
                AutomationDelivery(claim.run.delivery.sessionId, markers.toList(), draft.prompt, null),
            )
        } else {
            AutomationActionOutcome(
                AutomationRunStatus.ERROR,
                AutomationDelivery(
                    claim.run.delivery.sessionId,
                    markers.toList(),
                    null,
                    if (NOTIFICATION in missing) "AUTOMATION_NOTIFICATION_UNDELIVERED" else "AUTOMATION_TODO_UNDELIVERED",
                ),
                retryable = true,
            )
        }
    }

    /** Same run-stable tag as the notify track, so a later receipt reuses one notification slot. */
    override suspend fun notifyTerminal(runId: String, title: String, body: String): Boolean = withContext(Dispatchers.IO) {
        notification.show(
            ReminderFire(ScheduleId.parse(PREFIX + Digests.sha256Hex(runId.toByteArray(Charsets.UTF_8))), OccurrenceNo.positive(1)),
            ReminderDispatch(title, body.ifEmpty { title }),
        )
    }

    fun reminderFor(claim: AutomationClaim): ReminderFire = ReminderFire(
        ScheduleId.parse(PREFIX + Digests.sha256Hex(claim.run.id.toByteArray(Charsets.UTF_8))),
        OccurrenceNo.positive(1),
    )

    private fun log(channel: String, claim: AutomationClaim, state: String, started: Long) {
        logger.info(
            "automation.notify",
            com.deepstudent.core.common.json.JsonValue.obj(
                "owner" to com.deepstudent.core.common.json.JsonValue.text("workflow.automation"),
                "channel" to com.deepstudent.core.common.json.JsonValue.text(channel),
                "runId" to com.deepstudent.core.common.json.JsonValue.text(claim.run.id),
                "state" to com.deepstudent.core.common.json.JsonValue.text(state),
                "durationMs" to com.deepstudent.core.common.json.JsonValue.integer((System.nanoTime() - started) / 1_000_000L),
            ),
        )
    }

    private companion object {
        const val PREFIX = "a325."
        const val NOTIFICATION = "notification"
        const val TODO = "todo"
    }
}

/** Test/host factory for the notify channel only; agent turns still reject without a model. */
internal fun notifyOnly(logger: Logger, vfs: () -> SqlDatabase, sink: AutomationNotificationSink): AutomationActionPort =
    MainAutomationActions(
        vfs,
        logger,
        AutomationActionPort { throw DstuException(MainAutomationSchedules.agentModelRequired()) },
        sink,
    )
