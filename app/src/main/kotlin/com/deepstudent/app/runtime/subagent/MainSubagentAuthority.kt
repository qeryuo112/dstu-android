package com.deepstudent.app.runtime.subagent

import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.agent.chatWorkspaceRoot
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.WallClock
import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentDenial
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentQuery
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.api.subagent.SubagentResult
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.features.chat.backend.application.ChatGenerationTask
import com.deepstudent.features.chat.backend.subagent.SubagentOrchestrator
import com.deepstudent.features.chat.data.subagent.SqlSubagentStore
import com.deepstudent.features.chat.data.subagent.SubagentWorkspaceBinding
import com.deepstudent.features.workspace.api.agent.AgentWorkspace
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeRecordKey
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.RuntimeTaskQuery
import com.deepstudent.services.runtime.api.TaskCursor
import com.deepstudent.services.runtime.backend.TaskLedger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

internal suspend fun DstuApplication.agentSubagents(): MainSubagentAuthority = runtime().subagents

internal class MainSubagentEnablement(val binding: SubagentWorkspaceBinding)

internal class MainSubagentAuthority(
    ledger: TaskLedger,
    private val workspace: AgentWorkspace,
    chat: () -> SqlDatabase,
    private val clock: WallClock,
    private val logger: Logger,
) {
    private val enabled = ConcurrentHashMap<String, MainSubagentEnablement>()
    private val store by lazy { SqlSubagentStore(chat()) }
    private val tasks = object : RuntimeTaskQuery {
        override suspend fun snapshot(taskId: TaskId) = ledger.snapshot(taskId)
        override suspend fun events(taskId: TaskId, after: TaskCursor) = ledger.events(taskId, after)
    }

    suspend fun enable(sessionId: String): AutoCloseable {
        val binding = withContext(Dispatchers.IO) {
            if (!workspace.containsRoot(chatWorkspaceRoot(sessionId))) throw SubagentRejected(SubagentDenial.PARENT)
            store.bindSelectedWorkspace(sessionId, clock.now())
        }
        currentCoroutineContext().ensureActive()
        val token = MainSubagentEnablement(binding)
        check(enabled.putIfAbsent(sessionId, token) == null) { "subagents are already enabled for this session" }
        return AutoCloseable { enabled.remove(sessionId, token) }
    }

    suspend fun inbox(sessionId: String, task: RuntimeTaskGeneration): List<SubagentResult> = withContext(Dispatchers.IO) {
        val owner = owner(sessionId, task) ?: return@withContext emptyList()
        val results = mutableListOf<SubagentResult>()
        do {
            currentCoroutineContext().ensureActive()
            val page = store.inbox(SubagentQuery(owner, results.lastOrNull()?.run?.runId, limit = PAGE_SIZE))
            results.addAll(page)
        } while (page.size == PAGE_SIZE)
        results.toList()
    }

    suspend fun deliver(sessionId: String, task: RuntimeTaskGeneration, runId: String): SubagentDelivery = withContext(Dispatchers.IO) {
        val owner = owner(sessionId, task) ?: return@withContext SubagentDelivery.REJECTED
        try {
            RuntimeRecordKey.parse(runId)
        } catch (_: IllegalArgumentException) {
            return@withContext SubagentDelivery.REJECTED
        }
        currentCoroutineContext().ensureActive()
        store.deliver(owner, runId, clock.now())
    }

    suspend fun capture(sessionId: String): MainSubagentEnablement? = withContext(Dispatchers.IO) {
        enabled[sessionId]?.takeIf { it.binding == selectedBinding(sessionId) }
    }

    suspend fun live(token: MainSubagentEnablement, context: RuntimeTaskContext): RuntimeSnapshot? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (context.cancelRequested) throw CancellationException("parent task cancellation requested")
        val binding = token.binding
        if (enabled[binding.sessionId] !== token || selectedBinding(binding.sessionId) != binding) return@withContext null
        val task = RuntimeTaskGeneration(context.taskId, context.generation)
        matchingSnapshot(binding.sessionId, task)?.takeIf { it.hasActiveLease(clock.now()) }
    }

    fun orchestrator(worker: SubagentWorker) = SubagentOrchestrator(store, tasks, worker, clock, logger)

    suspend fun recover(published: RuntimeSnapshot) = withContext(Dispatchers.IO) {
        if (!published.state.terminal || published.ownership.generation <= 0L) return@withContext
        val session = published.chatSession() ?: return@withContext
        val task = RuntimeTaskGeneration(published.taskId, published.ownership.generation)
        if (matchingSnapshot(session, task)?.state?.terminal != true) return@withContext
        for (owner in store.localActiveOwners(task)) {
            if (owner.sessionId == session) store.recoverInterrupted(owner, clock.now())
        }
    }

    private suspend fun owner(sessionId: String, task: RuntimeTaskGeneration): SubagentOwner? {
        if (matchingSnapshot(sessionId, task) == null) return null
        val binding = selectedBinding(sessionId) ?: return null
        return SubagentOwner(binding.workspaceId, binding.sessionId, task)
    }

    private suspend fun matchingSnapshot(sessionId: String, task: RuntimeTaskGeneration): RuntimeSnapshot? =
        tasks.snapshot(task.taskId)?.takeIf { it.ownership.generation == task.generation && it.chatSession() == sessionId }

    private fun selectedBinding(sessionId: String): SubagentWorkspaceBinding? = try {
        if (workspace.containsRoot(chatWorkspaceRoot(sessionId))) store.boundWorkspace(sessionId) else null
    } catch (_: SubagentRejected) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val PAGE_SIZE = 100
    }
}

private fun RuntimeSnapshot.chatSession(): String? = if (kind == ChatGenerationTask.KIND) {
    ((submission.payload as? JsonValue.Object)?.get("sessionId") as? JsonValue.Text)?.value
} else {
    null
}

private fun RuntimeSnapshot.hasActiveLease(at: Instant): Boolean =
    state == RuntimeState.RUNNING && !execution.cancelRequested && ownership.ownerId != null && ownership.leaseUntil?.isAfter(at) == true
