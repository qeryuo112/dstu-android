package com.deepstudent.app.scheduling.automation

import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.data.automation.SqlAutomationStore
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduleId
import com.deepstudent.platform.background.scheduling.ScheduledWorkOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Delivers terminal receipts only. A run that already finished and still owes `notification_pending`
 * gets exactly one OS attempt on its own run-stable tag. It never starts a chat turn and never invents
 * a marker when the channel refused.
 *
 * A receipt is a fact of the finished run, not of today's definition: a later action change or a lost
 * model allowance must not suppress it. Only a definition that no longer exists is skipped.
 *
 * All entries are serialized by one [Mutex], so two concurrent callbacks cannot both observe the same
 * old pending state and both deliver.
 */
internal class AutomationNotices(
    private val store: SqlAutomationStore,
    private val actions: AutomationActionPort,
    private val clock: WallClock,
    private val logger: Logger = NoopLogger,
) {
    private val gate = Mutex()

    /** Transitional component-test entry for serialized delivery across definitions. */
    suspend fun deliverPending(limit: Int = 8): Int = gate.withLock { deliver(automationId = null, limit) }

    /**
     * Registers the earliest receipt this automation still owes. The token is the same ceiled instant
     * [run] will accept, and the registered time is that canonical millisecond, never the query `now`
     * and never a floored fraction, so a retry already scheduled in the future is not pulled earlier.
     * No receipt, no work.
     */
    suspend fun plan(automationId: String, executionId: ScheduleId, wake: AutomationWakeupPort) {
        gate.withLock {
            val due = store.nextPendingNotificationAt(automationId) ?: return
            val token = tokenOf(due)
            wake.enqueue(receiptId(executionId), OccurrenceNo.positive(token), Instant.ofEpochMilli(token))
        }
    }

    /**
     * Delivers the due receipts of [automationId] for exactly the receipt token [occurrence]. Any other
     * token is ignored without touching the receipt or the OS.
     *
     * [ScheduledWorkOutcome.Retry] is returned only while a receipt is genuinely still due for this same
     * token: the platform may wake the work slightly early because its delay floors to whole millis, and a
     * KEEP trigger cannot re-register itself from inside the run. Once the pass leaves a different durable
     * instant behind, the caller re-plans that new token in its `finally`.
     */
    suspend fun run(automationId: String, occurrence: OccurrenceNo): ScheduledWorkOutcome = gate.withLock {
        val due = store.nextPendingNotificationAt(automationId) ?: return@withLock ScheduledWorkOutcome.Done
        val token = tokenOf(due)
        if (occurrence.value != token) return@withLock ScheduledWorkOutcome.Done
        if (clock.now() < Instant.ofEpochMilli(token)) return@withLock ScheduledWorkOutcome.Retry
        deliver(automationId, LIMIT)
        val next = store.nextPendingNotificationAt(automationId) ?: return@withLock ScheduledWorkOutcome.Done
        if (tokenOf(next) == token) {
            ScheduledWorkOutcome.Retry
        } else {
            ScheduledWorkOutcome.Done
        }
    }

    /** One serialized pass over the due receipts, oldest first. Only a real OS delivery records the marker. */
    private suspend fun deliver(automationId: String?, limit: Int): Int {
        var delivered = 0
        for (run in store.pendingNotificationRuns(clock.now(), limit, automationId)) {
            // Only a definition that is really gone hides its receipt; a changed action does not.
            val definition = store.get(run.automationId) ?: continue
            try {
                if (deliverOne(run, definition.draft.name)) delivered += 1
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failing channel keeps the receipt; only the retry instant moves, never the marker.
                scheduleRetry(run)
            }
        }
        return delivered
    }

    private suspend fun deliverOne(run: AutomationRun, title: String): Boolean {
        if (NOTIFICATION in run.delivery.markers) {
            // Already delivered once: clear the stale pending marker and its time without calling the OS.
            return store.markDelivery(run, NOTIFICATION, present = true, alsoClear = PENDING)
        }
        val body = if (run.status == AutomationRunStatus.SUCCESS) {
            run.delivery.summary.orEmpty()
        } else {
            run.delivery.error.orEmpty()
        }
        val shown = withContext(Dispatchers.IO) { actions.notifyTerminal(run.id, title, body) }
        if (!shown) {
            scheduleRetry(run)
            return false
        }
        return store.markDelivery(run, NOTIFICATION, present = true, alsoClear = PENDING)
    }

    /** Keeps the receipt and moves only its retry instant; a fenced-out run records at most a stale fact. */
    private suspend fun scheduleRetry(run: AutomationRun) {
        val now = clock.now()
        val written = store.setPendingRetryAt(run, now.plusSeconds(RETRY_SECONDS), now)
        log(run, if (written) "retry" else "stale")
    }

    private fun log(run: AutomationRun, result: String) {
        logger.info(
            "automation.notice",
            com.deepstudent.core.common.json.JsonValue.obj(
                "owner" to com.deepstudent.core.common.json.JsonValue.text(OWNER),
                "runId" to com.deepstudent.core.common.json.JsonValue.text(run.id),
                "result" to com.deepstudent.core.common.json.JsonValue.text(result),
            ),
        )
    }

    companion object {
        /** Automation execution keys and receipt keys share this domain prefix. */
        const val PREFIX = "a325."

        /** Receipt keys live beside execution keys, never equal to them. */
        const val RECEIPT_PREFIX = "a325.receipt."

        /** The business suffix is exactly the lower-case hex of the existing execution hash. */
        private val HASH = Regex("[0-9a-f]{64}")

        private const val LIMIT = 8
        private const val RETRY_SECONDS = 300L
        private const val NOTIFICATION = "notification"
        private const val PENDING = "notification_pending"
        private const val OWNER = "workflow.automation.notice"

        /**
         * The one millisecond token both [plan] and [run] use: the instant ceiled to a positive epoch
         * millisecond, so a sub-millisecond finish never floors into an instant that is already past.
         */
        internal fun tokenOf(at: Instant): Long {
            val floor = at.toEpochMilli()
            val ceiled = if (at.nano % 1_000_000 == 0) floor else floor + 1
            return ceiled.coerceAtLeast(1)
        }

        /** The receipt key for one automation execution key; the hash is copied, not recomputed. */
        fun receiptId(executionId: ScheduleId): ScheduleId {
            require(executionId.value.startsWith(PREFIX) && !executionId.value.startsWith(RECEIPT_PREFIX)) {
                "not an automation execution id"
            }
            require(HASH.matches(executionId.value.removePrefix(PREFIX))) { "not an automation execution id" }
            return ScheduleId.parse(RECEIPT_PREFIX + executionId.value.removePrefix(PREFIX))
        }

        /** The execution key owned by [receiptId], or `null` for any other domain or a malformed suffix. */
        fun executionId(receiptId: ScheduleId): ScheduleId? {
            if (!receiptId.value.startsWith(RECEIPT_PREFIX)) return null
            val hash = receiptId.value.removePrefix(RECEIPT_PREFIX)
            if (!HASH.matches(hash)) return null
            return ScheduleId.parseOrNull(PREFIX + hash)
        }
    }
}
