package com.deepstudent.features.chat.data.subagent

import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentQuery
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentResult
import com.deepstudent.features.chat.api.subagent.SubagentStatus
import com.deepstudent.features.chat.backend.subagent.SubagentAdmission
import com.deepstudent.features.chat.backend.subagent.SubagentOutcome
import com.deepstudent.features.chat.backend.subagent.SubagentStart
import com.deepstudent.features.chat.backend.subagent.SubagentStore
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import kotlinx.coroutines.CancellationException
import java.time.Instant

/** The caller owns the migrated chat_v2 handle. No read/reopen schedules work. */
class SqlSubagentStore(private val database: SqlDatabase) : SubagentStore {
    init {
        require(database.migrationReport?.database == SharedDatabase.CHAT_V2) { "a migrated chat database is required" }
        database.transaction { initializeSubagents() }
    }

    /** Persists the host's selection; neither this call nor a persisted link grants execution authority. */
    fun bindSelectedWorkspace(sessionId: String, at: Instant): SubagentWorkspaceBinding =
        boundWorkspace(sessionId) ?: database.transaction { bindWorkspace(sessionId, at) }

    fun boundWorkspace(sessionId: String): SubagentWorkspaceBinding? = database.readSnapshot { readWorkspaceBinding(sessionId) }

    fun localActiveOwners(task: RuntimeTaskGeneration): List<SubagentOwner> = database.activeSubagentOwners(task)

    override fun admit(parent: SubagentParent, requests: List<SubagentRequest>, now: Instant): List<SubagentAdmission> =
        database.transaction { admitSubagents(parent, requests, now) }

    override fun start(owner: SubagentOwner, runId: String, now: Instant): SubagentStart = database.transaction {
        val row = ownedRun(owner, runId) ?: return@transaction SubagentStart.CLOSED
        if (row.status != SubagentStatus.PENDING || !ownsWorkspace(owner)) return@transaction SubagentStart.CLOSED
        if (runningSubagents() >= SubagentLimits.MAX_PARALLEL) return@transaction SubagentStart.AT_CAPACITY
        transitionSubagent(owner, row, SubagentStatus.RUNNING, now)
        SubagentStart.STARTED
    }

    override fun finish(
        owner: SubagentOwner,
        runId: String,
        outcome: SubagentOutcome,
        now: Instant,
        parentActive: () -> Boolean,
    ): Boolean = database.transaction {
        if (!parentActive()) return@transaction false
        val row = ownedRun(owner, runId) ?: return@transaction false
        val committed = completeSubagent(owner, row, outcome, now)
        if (committed && !parentActive()) throw CancellationException("parent task no longer owns execution")
        committed
    }

    override fun cancel(owner: SubagentOwner, runIds: List<String>, now: Instant): List<String> = database.transaction {
        runIds.distinct().filter { id -> ownedRun(owner, id)?.let { completeSubagent(owner, it, SubagentOutcome.Cancelled, now) } == true }
    }

    override fun recoverInterrupted(owner: SubagentOwner, now: Instant): Int = database.transaction {
        activeSubagents(owner).onEach { row ->
            if (row.status == SubagentStatus.RUNNING) {
                transitionSubagent(owner, row, SubagentStatus.UNKNOWN, now)
            } else {
                completeSubagent(owner, row, SubagentOutcome.Cancelled, now)
            }
        }.size
    }

    override fun result(owner: SubagentOwner, runId: String): SubagentResult? = database.subagentResult(owner, runId)
    override fun results(query: SubagentQuery): List<SubagentResult> = database.subagentResults(query, deliveredOnly = false)
    override fun inbox(query: SubagentQuery): List<SubagentResult> = database.subagentResults(query, deliveredOnly = true)

    override fun deliver(owner: SubagentOwner, runId: String, now: Instant): SubagentDelivery =
        database.transaction { consumeSubagent(owner, runId, now) }
}
