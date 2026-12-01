package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.script.ScriptCompletionSource
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.MonotonicClock
import com.deepstudent.core.common.time.SystemMonotonicClock
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeProjectionChange
import com.deepstudent.services.runtime.api.RuntimeProjectionResult
import com.deepstudent.services.runtime.api.RuntimeProjectionStore
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.api.TaskKind
import com.deepstudent.services.runtime.api.TaskSubmission
import com.deepstudent.services.runtime.backend.CapabilityBroker
import com.deepstudent.services.runtime.backend.HandlerRegistry
import com.deepstudent.services.runtime.backend.LeaseManager
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.runtime.backend.TaskIdSource
import com.deepstudent.services.runtime.backend.TaskSupervisor
import com.deepstudent.services.script.api.ScriptEngine
import com.deepstudent.services.script.backend.ScriptReceipt
import com.deepstudent.services.script.backend.ScriptReceiptStore
import com.deepstudent.services.script.data.SqlScriptReceiptStore
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.backend.ToolDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/**
 * Test-only wiring for one PTC script turn over the real runtime/chat SQLite ledgers, the real
 * capability broker and a separate script receipt database. Only the no-I/O add handler runs here.
 */
internal class S317ScriptFixture(
    root: File,
    private val confirmationMillis: Long = 8_000,
    durationMillis: Long = 8_000,
    private val monotonicClock: MonotonicClock = SystemMonotonicClock,
) : AutoCloseable {
    private val base = S317CapabilityFixture(root, confirmationMillis, durationMillis)
    val ledger = base.ledger
    val epochs = base.epochs
    val clock = base.clock
    val kind = TaskKind.parse("s317.script")
    val taskId = TaskId.parse("s317-script-task")
    private val scriptDb: SqlDatabase = DatabaseFactory.openLocal(File(root, "script.db"))
    val store: SqlScriptReceiptStore = SqlScriptReceiptStore(scriptDb)
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Default)

    fun broker(projections: RuntimeProjectionStore = ledger): CapabilityBroker =
        CapabilityBroker(projections, ledger, epochs, clock, confirmationMillis)

    fun countingAdd(calls: java.util.concurrent.atomic.AtomicInteger): ToolHandler = base.countingAdd(calls)

    fun dispatcher(handler: ToolHandler): ToolDispatcher = base.dispatcher(handler)

    fun handler(
        engine: ScriptEngine,
        dispatcher: ToolDispatcher,
        broker: CapabilityBroker,
        receipts: ScriptReceiptStore = store,
    ): RuntimeTaskHandler = S317ScriptRuntimeHandler(engine, receipts, dispatcher, broker, monotonicClock, NoopLogger)

    fun start(handler: RuntimeTaskHandler, payload: JsonValue): RuntimeController {
        val supervisor = TaskSupervisor(
            scope,
            ledger,
            LeaseManager(ledger, clock, "s317-script-test", Duration.ofSeconds(30)),
            HandlerRegistry(mapOf(kind to handler), completionSources = mapOf(kind to ScriptCompletionSource(store))),
            clock,
            NoopLogger,
        )
        val controller = RuntimeController(ledger, supervisor, TaskIdSource { taskId }, clock, pollMillis = 20)
        runBlocking { controller.submit(TaskSubmission(kind, payload)) }
        return controller
    }

    suspend fun ticket(broker: CapabilityBroker): CapabilityTicket = withTimeout(AWAIT_MILLIS) {
        broker.pending().first { it.isNotEmpty() }.single()
    }

    suspend fun ticketCleared(broker: CapabilityBroker) = withTimeout(AWAIT_MILLIS) {
        broker.pending().first { it.isEmpty() }
    }

    suspend fun terminal(controller: RuntimeController): RuntimeSnapshot = withTimeout(TERMINAL_MILLIS) {
        controller.observeSnapshots(taskId).first { it?.state?.terminal == true && it.ownership.ownerId == null }
            ?: error("terminal snapshot missing")
    }

    suspend fun snapshot(): RuntimeSnapshot? = ledger.snapshot(taskId)

    suspend fun approvals(task: RuntimeTaskGeneration): List<com.deepstudent.services.runtime.api.RuntimeApprovalRecord> =
        ledger.approvals(task, null, 20)

    suspend fun auditCodes(task: RuntimeTaskGeneration): List<String> = base.auditCodes(task)

    suspend fun receipt(): ScriptReceipt? {
        val current = ledger.snapshot(taskId) ?: return store.findReceipt(taskId, 1L)
        return store.findReceipt(taskId, current.ownership.generation)
    }

    override fun close() {
        runBlocking { job.cancelAndJoin() }
        scriptDb.close()
        base.close()
    }

    private companion object {
        const val AWAIT_MILLIS = 5_000L
        const val TERMINAL_MILLIS = 15_000L

        fun payload(script: String, maxCalls: Int = 50, wallTimeMillis: Long? = null): JsonValue {
            val builder = JsonValue.Object.Builder()
                .put("script", script)
                .put("maxCalls", maxCalls.toLong())
            if (wallTimeMillis != null) builder.put("wallTimeMillis", wallTimeMillis)
            return builder.build()
        }
    }
}

/** Deterministic monotonic clock so the script wall deadline can be advanced without sleeping. */
internal class TestMonotonicClock(startNanos: Long = 0) : MonotonicClock {
    private val nanos = AtomicLong(startNanos)

    override fun nowNanos(): Long = nanos.get()

    fun advanceMillis(millis: Long) {
        nanos.addAndGet(millis * 1_000_000L)
    }
}

/** Test-only latch on the real broker's CANCELLED settlement write. */
internal class LatchingProjectionStore(private val delegate: RuntimeProjectionStore) : RuntimeProjectionStore by delegate {
    val settlementEntered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    override suspend fun apply(
        task: RuntimeTaskGeneration,
        change: RuntimeProjectionChange,
        now: java.time.Instant,
    ): RuntimeProjectionResult {
        if (change is RuntimeProjectionChange.ResolveApproval && change.state == RuntimeApprovalState.CANCELLED) {
            settlementEntered.complete(Unit)
            release.await()
        }
        return delegate.apply(task, change, now)
    }
}

/** Test-only observer around the real receipt store; records the ticket state at commit time. */
internal class ObservingReceiptStore(private val delegate: ScriptReceiptStore, private val projections: RuntimeProjectionStore) :
    ScriptReceiptStore by delegate {
    val commitStarted = CompletableDeferred<Unit>()
    val commitFinished = CompletableDeferred<Unit>()

    @Volatile
    var approvalStateAtCommit: RuntimeApprovalState? = null

    override suspend fun commit(receipt: ScriptReceipt) {
        commitStarted.complete(Unit)
        val task = RuntimeTaskGeneration(receipt.taskId, receipt.generation)
        approvalStateAtCommit = projections.approvals(task, null, 20).single().state
        delegate.commit(receipt)
        commitFinished.complete(Unit)
    }
}

/**
 * Test-only gate around the real approval settlement. On the original production path the broker
 * finishes on the interrupted `dstu-script-tool` worker, so this waits (bounded) for the real
 * Future interrupt before forwarding the CANCELLED resolution. A fixed adapter writes from a
 * non-worker thread and forwards immediately.
 */
internal class InterruptGateProjectionStore(
    private val delegate: RuntimeProjectionStore,
    private val workerPrefix: String = "dstu-script-tool",
) : RuntimeProjectionStore by delegate {
    @Volatile var workerThreadReachedWrite = false

    @Volatile var sawInterrupt = false

    @Volatile var writeThread: String? = null

    @Volatile var writeInterrupted = false

    @Volatile var failure: Throwable? = null

    override suspend fun apply(
        task: RuntimeTaskGeneration,
        change: RuntimeProjectionChange,
        now: java.time.Instant,
    ): RuntimeProjectionResult {
        if (change is RuntimeProjectionChange.ResolveApproval && change.state == RuntimeApprovalState.CANCELLED) {
            val thread = Thread.currentThread()
            writeThread = thread.name
            if (thread.name.startsWith(workerPrefix)) {
                workerThreadReachedWrite = true
                val deadline = System.nanoTime() + 2_000_000_000L
                while (!thread.isInterrupted && System.nanoTime() < deadline) {
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L)
                }
                sawInterrupt = thread.isInterrupted
            }
            writeInterrupted = Thread.currentThread().isInterrupted
            return try {
                delegate.apply(task, change, now)
            } catch (failure: Throwable) {
                this.failure = failure
                throw failure
            }
        }
        return delegate.apply(task, change, now)
    }
}
