package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.script.ScriptCompletionSource
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.platform.database.DatabaseFactory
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
import com.deepstudent.services.script.api.ScriptEngine
import com.deepstudent.services.script.api.ScriptExecutionRequest
import com.deepstudent.services.script.api.ScriptExecutionResult
import com.deepstudent.services.script.api.ScriptExecutionStats
import com.deepstudent.services.script.api.ScriptFailureKind
import com.deepstudent.services.script.api.ScriptLimits
import com.deepstudent.services.script.api.ScriptToolResult
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.data.SqlS321PtcReceiptStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal class S321PtcChildTasksFixture(root: File) : AutoCloseable {
    private val base = S317CapabilityFixture(root, confirmationMillis = 8_000)
    private val database = DatabaseFactory.openLocal(root.resolve("script.db"))
    private val receipts = SqlS321PtcReceiptStore(database)
    private val job = SupervisorJob()
    private val parentHandler = AtomicReference<RuntimeTaskHandler>()
    val ledger = base.ledger
    val broker = base.broker
    val executions = AtomicInteger()
    val addResult = AtomicReference<JsonValue>()
    val engineLimits = AtomicReference<ScriptLimits>()
    val controller: RuntimeController = createController()
    private val childTasks = MainPtcChildTasks(controller, receipts, base.clock)

    private fun createController(): RuntimeController {
        val handler = MainPtcChildHandler(
            { controller },
            receipts,
            MainRuntimeTools(broker, base.binding().uid, NoopLogger),
            object : ScriptEngine {
                override fun execute(request: ScriptExecutionRequest): ScriptExecutionResult = executeScript(request)
            },
            base.clock,
        )
        val registry = HandlerRegistry(
            mapOf(
                parentKind to RuntimeTaskHandler { context, payload -> parentHandler.get().execute(context, payload) },
                childKind to handler,
            ),
            mapOf(childKind to ScriptCompletionSource(receipts)),
        )
        val supervisor = TaskSupervisor(
            CoroutineScope(job + Dispatchers.Default),
            ledger,
            LeaseManager(ledger, base.clock, "s321-child-test", Duration.ofSeconds(30)),
            registry,
            base.clock,
            NoopLogger,
        )
        val ids = AtomicInteger()
        return RuntimeController(ledger, supervisor, TaskIdSource { TaskId.parse("s321-child-${ids.incrementAndGet()}") }, base.clock, 20)
    }

    suspend fun startParent(handler: suspend (RuntimeTaskContext) -> Unit): TaskId {
        parentHandler.set(RuntimeTaskHandler { context, _ -> handler(context) })
        return controller.submit(TaskSubmission(parentKind)).taskId
    }

    suspend fun runChild(parent: RuntimeTaskContext, key: String, arguments: JsonValue.Object): ScriptReceipt =
        childTasks.run(parent, key, arguments, limits)

    suspend fun submitFromParent(parent: RuntimeSnapshot, arguments: JsonValue.Object): TaskId {
        val submission = MainPtcChildSubmission(MainPtcChildSubmission.Parent.capture(parent), arguments, limits)
        return controller.submit(TaskSubmission(childKind, submission.encode())).taskId
    }

    suspend fun terminal(taskId: TaskId): RuntimeSnapshot = withTimeout(5_000) {
        checkNotNull(controller.observeSnapshots(taskId).first { it?.state?.terminal == true && it.ownership.ownerId == null })
    }

    suspend fun snapshot(taskId: TaskId) = checkNotNull(controller.snapshot(taskId))
    suspend fun ticket() = base.ticket()
    suspend fun approvals(child: RuntimeTaskGeneration) = ledger.approvals(child, null, 10)
    suspend fun readReceipt(child: RuntimeSnapshot) = receipts.findReceipt(child.taskId, child.ownership.generation)

    suspend fun readPage(receipt: ScriptReceipt, handle: JsonValue.Object, offset: Long, limit: Int) =
        childTasks.readPage(receipt, handle, offset, limit)

    private fun executeScript(request: ScriptExecutionRequest): ScriptExecutionResult {
        executions.incrementAndGet()
        engineLimits.set(request.limits)
        if (request.source !=
            ADD_SOURCE
        ) {
            return ScriptExecutionResult.Success(JsonValue.integer(request.source.toLong()), ScriptExecutionStats())
        }
        val args = JsonValue.Object.Builder().put("a", 19).put("b", 23).build()
        return when (val result = request.tools.call(S316BuiltinToolCatalog.ADD, args)) {
            is ScriptToolResult.Success -> {
                val sum = checkNotNull((result.value as JsonValue.Object)["sum"])
                addResult.set(sum)
                val output = JsonValue.obj("sum" to sum, "text" to JsonValue.text(unicode))
                ScriptExecutionResult.Success(output, ScriptExecutionStats())
            }

            is ScriptToolResult.Fatal -> ScriptExecutionResult.Failure(result.kind, result.message, ScriptExecutionStats())

            is ScriptToolResult.Failure -> ScriptExecutionResult.Failure(ScriptFailureKind.ENGINE, result.code, ScriptExecutionStats())
        }
    }

    override fun close() {
        runBlocking { job.cancelAndJoin() }
        database.close()
        base.close()
    }

    companion object {
        private val parentKind = TaskKind.parse("s321.test_parent")
        private val childKind = MainPtcChildTasks.KIND
        private const val ADD_SOURCE = "call('builtin-script_add', {a: 19, b: 23}).sum"
        val unicode: String = "字🙂".repeat(2_500)
        val limits = ScriptLimits(maxToolCalls = 1, wallTime = Duration.ofSeconds(20), maxResultBytes = 64 * 1_024)
        val addScript = JsonValue.Object.Builder().put("script", ADD_SOURCE).put("max_calls", 3).put("timeout_secs", 60).build()
        val scalarScript = JsonValue.Object.Builder().put("script", "42").build()
    }
}
