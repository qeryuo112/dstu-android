package com.deepstudent.app.runtime.subagent

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentQuota
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentTask
import com.deepstudent.features.chat.api.subagent.SubagentWorker
import com.deepstudent.features.chat.backend.subagent.SubagentOrchestrator
import com.deepstudent.features.chat.data.subagent.SqlSubagentStore
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.runtime.data.SqlTaskLedger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.time.Duration
import java.util.UUID

internal suspend fun withS322Fixture(block: suspend S322SubagentFixture.() -> Unit) {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val directory = File(context.cacheDir, "s322-${UUID.randomUUID()}").apply { check(mkdir()) }
    val fixture = S322SubagentFixture(context, directory)
    try {
        withTimeout(20_000) { fixture.block() }
    } finally {
        withContext(NonCancellable) { fixture.close() }
    }
}

internal class S322SubagentFixture(context: Context, private val directory: File) {
    private val source = BundledMigrationSource(context)
    private val runtimeDb = DatabaseFactory.openLocal(directory.resolve("runtime.db"))
    private val ledger = SqlTaskLedger(runtimeDb)
    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + Dispatchers.IO)
    private val clock = SystemWallClock
    private val correlation = CorrelationId.parse("s322-parent-fixture")
    private val workspaceId = "ws_s322_fixture"
    private val sessionId = "sess_s322_fixture"
    private val taskId = TaskId.parse("task_s322_parent")
    private val scenario = CompletableDeferred<Scenario>()
    private val entered = CompletableDeferred<SubagentParent>()
    private val registry = HandlerRegistry(mapOf(kind to RuntimeTaskHandler { context, _ -> execute(context) }))
    private val leases = LeaseManager(ledger, clock, "s322-fixture", Duration.ofSeconds(30))
    private val supervisor = TaskSupervisor(scope, ledger, leases, registry, clock, AndroidOperationLogger)
    val runtime = RuntimeController(ledger, supervisor, TaskIdSource { taskId }, clock, pollMillis = 15)
    var chat: SqlDatabase = openChat()
        private set

    init {
        chat.execute(
            "INSERT INTO workspace_index(workspace_id,creator_session_id,created_at,updated_at) VALUES (?,?,?,?)",
            listOf(workspaceId, sessionId, clock.now().toString(), clock.now().toString()).map(SqlValue::Text),
        )
    }

    fun engine(worker: SubagentWorker, parallel: Int = 2) =
        SubagentOrchestrator(SqlSubagentStore(chat), runtime, worker, clock, logger = AndroidOperationLogger, parallelism = parallel)

    suspend fun start(
        depth: Int = 0,
        budget: ChatRunBudget = ChatRunBudget(sessionId),
        block: suspend (RuntimeTaskContext, SubagentParent) -> Unit,
    ): SubagentParent {
        check(scenario.complete(Scenario(depth, budget, block)))
        check(runtime.submit(TaskSubmission(kind, correlationId = correlation)).taskId == taskId)
        return entered.await()
    }

    suspend fun terminal(): RuntimeSnapshot = runtime.observeSnapshots(taskId).filterNotNull().first { it.state.terminal }

    fun reopen() {
        chat.close()
        chat = openChat()
    }

    fun outbox() = chat.query("SELECT run_id,state,payload_json,attempt_count FROM completion_outbox ORDER BY run_id") {
        S322OutboxRow(it.text(0), it.text(1), it.text(2), it.long(3))
    }

    fun taskStates() = chat.query("SELECT id,status FROM subagent_task") { it.text(0) to it.text(1) }.toMap()

    suspend fun close() {
        scopeJob.cancelAndJoin()
        chat.use { runtimeDb.close() }
        directory.deleteRecursively()
    }

    private suspend fun execute(context: RuntimeTaskContext) {
        val scenario = scenario.await()
        val owner = SubagentOwner(workspaceId, sessionId, RuntimeTaskGeneration(context.taskId, context.generation))
        val parent = SubagentParent(owner, scenario.depth, scenario.budget, clock.now().plusSeconds(120), correlation)
        entered.complete(parent)
        scenario.run(context, parent)
    }

    private fun openChat() = DatabaseFactory.openShared(directory.resolve("chat_v2.db"), SharedDatabase.CHAT_V2, source)

    private data class Scenario(val depth: Int, val budget: ChatRunBudget, val run: suspend (RuntimeTaskContext, SubagentParent) -> Unit)

    private companion object {
        val kind = TaskKind.parse("fixture.s322.parent")
    }
}

internal data class S322OutboxRow(val runId: String, val state: String, val payload: String, val attempts: Long)

internal fun s322Request(key: String, kind: SubagentTask, tokens: ULong = 10uL) =
    SubagentRequest(key, kind, "fixed synthetic work", SubagentQuota(tokens, 0, 60_000))
