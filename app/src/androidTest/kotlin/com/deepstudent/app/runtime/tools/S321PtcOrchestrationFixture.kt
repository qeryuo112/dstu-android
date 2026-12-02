package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.engines.quickjs.QuickJsScriptEngine
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.script.data.SqlS321PtcReceiptStore
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

internal class S321PtcOrchestrationFixture : AutoCloseable {
    private val root = s317DeviceTempDirectory("s321-ptc-")
    private val base = S317CapabilityFixture(root)
    private val file = root.resolve("s321-ptc.db")
    private var db: SqlDatabase? = DatabaseFactory.openLocal(file)
    private val receipts = SqlS321PtcReceiptStore(requireNotNull(db))
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + Dispatchers.Default)
    private val kind = TaskKind.parse("s321.ptc")
    val calls = AtomicInteger()
    val broker get() = base.broker
    val ledger get() = base.ledger
    val taskId = TaskId.parse("s321-ptc-task")

    private val registry = ToolRegistry().apply {
        register(S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD), base.countingAdd(calls))
        register(
            S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ECHO),
            S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ECHO),
        )
    }
    private val bindingResolver = ToolBindingResolver { _, _, _ -> base.binding() }

    suspend fun start(script: String, maxCalls: Int = 50): RuntimeController {
        val handler = S321PtcRun(QuickJsScriptEngine(), receipts, registry, bindingResolver, broker)
        val supervisor = TaskSupervisor(
            scope,
            ledger,
            LeaseManager(ledger, base.clock, "s321-ptc-test", Duration.ofSeconds(30)),
            HandlerRegistry(mapOf(kind to handler), completionSources = mapOf(kind to handler.completionSource)),
            base.clock,
            NoopLogger,
        )
        val runtime = RuntimeController(ledger, supervisor, TaskIdSource { taskId }, base.clock, pollMillis = 20)
        runtime.submit(
            TaskSubmission(
                kind,
                JsonValue.Object.Builder().put("script", script).put("max_calls", maxCalls).put("timeout_secs", 20).build(),
            ),
        )
        return runtime
    }

    suspend fun ticket() = base.ticket()
    suspend fun ticketCleared() = base.ticketCleared()

    suspend fun terminal(runtime: RuntimeController): RuntimeSnapshot = withTimeout(15_000) {
        requireNotNull(runtime.observeSnapshots(taskId).first { it?.state?.terminal == true && it.ownership.ownerId == null }).also {
            awaitIdle()
        }
    }

    suspend fun awaitIdle() = withTimeout(5_000) {
        while (owner.children.any()) delay(10)
    }

    suspend fun <T> reopened(verify: suspend (SqlS321PtcReceiptStore, SqlDatabase) -> T): T {
        awaitIdle()
        requireNotNull(db).close()
        db = null
        return DatabaseFactory.openLocal(file).use { reopened -> verify(SqlS321PtcReceiptStore(reopened), reopened) }
    }

    override fun close() {
        runBlocking { owner.cancelAndJoin() }
        db?.close()
        base.close()
    }
}
