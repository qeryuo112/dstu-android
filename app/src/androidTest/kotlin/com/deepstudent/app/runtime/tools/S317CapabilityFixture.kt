package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeTaskContext
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.api.TaskCursor
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.runtime.data.SqlCapabilityEpochStore
import com.deepstudent.services.runtime.data.SqlTaskLedger
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.api.ToolCaller
import com.deepstudent.services.tools.api.ToolDispatchResult
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolOrigin
import com.deepstudent.services.tools.api.ToolPreparation
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.api.ToolTurnState
import com.deepstudent.services.tools.backend.ToolDispatcher
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * Test-only composition of the real runtime stack (SQLite task ledger, real capability broker,
 * supervisor/controller) around the S317 approval gate. Only synthetic tool handlers and a
 * no-I/O add run here; nothing opens a network or a real system tool.
 */
internal class S317CapabilityFixture(
    private val root: File,
    private val confirmationMillis: Long = DEFAULT_CONFIRMATION_MILLIS,
    private val durationMillis: Long = DEFAULT_DURATION_MILLIS,
) : AutoCloseable {
    val runtime: SqlDatabase = DatabaseFactory.openLocal(File(root, "runtime.db"))
    val chat: SqlDatabase = openChat(root)
    val ledger = SqlTaskLedger(runtime)
    val epochs = SqlCapabilityEpochStore(chat)
    val clock = SystemWallClock
    val broker = CapabilityBroker(ledger, ledger, epochs, clock, confirmationMillis)
    val kind = com.deepstudent.services.runtime.api.TaskKind.parse("s317.approval")
    val taskId = TaskId.parse("s317-task")
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Default)

    fun caller(): ToolCaller = ToolCaller(ToolOrigin.CHAT, CALLER_PRINCIPAL)

    fun binding(): ToolBinding = ToolBinding(ToolTarget.APP, Process.myUid(), null, durationMillis, OUTPUT_BYTES)

    fun arguments(): JsonValue = JsonValue.obj("a" to JsonValue.integer(-2), "b" to JsonValue.integer(5))

    fun invocation(): ToolInvocation = ToolInvocation(CALL_ID, S316BuiltinToolCatalog.ADD, arguments())

    fun countingAdd(calls: AtomicInteger): ToolHandler = ToolHandler { value ->
        calls.incrementAndGet()
        S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ADD).handle(value)
    }

    fun dispatcher(handler: ToolHandler, binding: ToolBinding = binding()): ToolDispatcher {
        val registry = ToolRegistry()
        registry.register(S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD), handler)
        val resolver = ToolBindingResolver { _, _, _ -> binding }
        return ToolDispatcher(registry, resolver)
    }

    suspend fun dispatch(dispatcher: ToolDispatcher, context: RuntimeTaskContext): ToolDispatchResult {
        val session = ToolSession(caller(), S317CapabilityGate(broker, context), ToolTurnState())
        val preparation = dispatcher.prepare(session, invocation())
        check(preparation is ToolPreparation.Ready) { "fixture prepare was rejected: $preparation" }
        return dispatcher.execute(preparation.call)
    }

    fun start(handler: RuntimeTaskHandler): RuntimeController {
        val supervisor = TaskSupervisor(
            scope,
            ledger,
            LeaseManager(ledger, clock, "s317-test", Duration.ofSeconds(30)),
            HandlerRegistry(mapOf(kind to handler)),
            clock,
            NoopLogger,
        )
        val controller = RuntimeController(ledger, supervisor, TaskIdSource { taskId }, clock, pollMillis = 20)
        runBlocking { controller.submit(com.deepstudent.services.runtime.api.TaskSubmission(kind)) }
        return controller
    }

    suspend fun generation(): RuntimeTaskGeneration = RuntimeTaskGeneration(taskId, ledger.snapshot(taskId)?.ownership?.generation ?: 1L)

    suspend fun ticket(): CapabilityTicket = withTimeout(AWAIT_MILLIS) {
        broker.pending().first { it.isNotEmpty() }.single()
    }

    suspend fun ticketCleared() = withTimeout(AWAIT_MILLIS) {
        broker.pending().first { it.isEmpty() }
    }

    suspend fun terminal(controller: RuntimeController): RuntimeSnapshot = withTimeout(TERMINAL_MILLIS) {
        controller.observeSnapshots(taskId).first { it?.state?.terminal == true && it.ownership.ownerId == null }
            ?: error("terminal snapshot missing")
    }

    suspend fun auditCodes(task: RuntimeTaskGeneration): List<String> = ledger.audit(task, TaskCursor.ZERO, 50).map { it.code.value }

    override fun close() {
        runBlocking { job.cancelAndJoin() }
        chat.close()
        runtime.close()
        root.deleteRecursively()
    }

    private companion object {
        const val OUTPUT_BYTES = 65_536
        const val DEFAULT_CONFIRMATION_MILLIS = 8_000L
        const val DEFAULT_DURATION_MILLIS = 8_000L
        const val CALLER_PRINCIPAL = "chat-principal"
        const val CALL_ID = "call-1"
        const val AWAIT_MILLIS = 5_000L
        const val TERMINAL_MILLIS = 15_000L

        fun openChat(root: File): SqlDatabase = DatabaseFactory.openShared(
            File(root, "chat_v2.db"),
            SharedDatabase.CHAT_V2,
            BundledMigrationSource(InstrumentationRegistry.getInstrumentation().targetContext),
        )
    }
}

internal fun s317DeviceTempDirectory(prefix: String): File =
    Files.createTempDirectory(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath(), prefix).toFile()
