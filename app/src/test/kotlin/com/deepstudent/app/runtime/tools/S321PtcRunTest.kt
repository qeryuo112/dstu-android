package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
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
import com.deepstudent.services.script.data.SqlS321PtcReceiptStore
import com.deepstudent.services.tools.api.ToolBindingResolver
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class S321PtcRunTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun invalidFrozenRequestNeverReachesEngineAndKeepsTypedReceipt() = runBlocking {
        Fixture(folder.newFolder()).use { fixture ->
            val executions = AtomicInteger()
            val engine = fixture.engine {
                executions.incrementAndGet()
                success(JsonValue.integer(3))
            }
            val payload = JsonValue.obj("script" to JsonValue.text("1 + 2"), "max_calls" to JsonValue.text("1"))
            val snapshot = fixture.terminal(fixture.start(engine, payload))
            assertEquals(0, executions.get())
            assertFailure(fixture, snapshot, ScriptFailureKind.INVALID_REQUEST)
        }
    }

    @Test
    fun missingRegistrationCannotReachBindingOrReturnSuccess() = runBlocking {
        Fixture(folder.newFolder(), registerAdd = false).use { fixture ->
            val engine = fixture.engine { addThenResult(it) }
            val snapshot = fixture.terminal(fixture.start(engine))
            assertFailure(fixture, snapshot, ScriptFailureKind.POLICY_VIOLATION)
            assertEquals(0, fixture.bindingLookups.get())
            assertEquals(0, fixture.calls.get())
            assertTrue(fixture.approvals(snapshot).isEmpty())
        }
    }

    @Test
    fun deniedTicketCannotLeadToMaterializedSuccess() = runBlocking {
        Fixture(folder.newFolder()).use { fixture ->
            val runtime = fixture.start(fixture.engine { addThenResult(it) })
            val ticket = fixture.base.ticket()
            assertTrue(fixture.base.broker.decide(ticket.address, false))
            val snapshot = fixture.terminal(runtime)
            assertEquals(RuntimeApprovalState.DENIED, fixture.approvals(snapshot).single().state)
            assertEquals(0, fixture.calls.get())
            assertFailure(fixture, snapshot, ScriptFailureKind.POLICY_VIOLATION)
        }
    }

    @Test
    fun runtimeProjectsTheDurableResultLimitRatherThanEngineSuccess() = runBlocking {
        Fixture(folder.newFolder()).use { fixture ->
            val engine = fixture.engine { success(JsonValue.array(List(3_000) { JsonValue.integer(1) })) }
            val snapshot = fixture.terminal(fixture.start(engine, parentLimits = ScriptLimits(maxResultBytes = 7_000)))
            assertFailure(fixture, snapshot, ScriptFailureKind.RESULT_LIMIT)
            val checkpoint = snapshot.execution.checkpoint as? JsonValue.Object
            assertEquals(JsonValue.text("failed"), checkpoint?.get("stage"))
        }
    }

    private class Fixture(root: File, registerAdd: Boolean = true) : AutoCloseable {
        val base = S317CapabilityFixture(root)
        private val db = DatabaseFactory.openLocal(root.resolve("s321.db"))
        val store = SqlS321PtcReceiptStore(db)
        private val owner = SupervisorJob()
        private val kind = TaskKind.parse("s321.ptc")
        val taskId = TaskId.parse("s321-host-ptc")
        val calls = AtomicInteger()
        val bindingLookups = AtomicInteger()
        private val registry = ToolRegistry().apply {
            if (registerAdd) register(S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD), base.countingAdd(calls))
        }
        private val resolver = ToolBindingResolver { _, _, _ ->
            bindingLookups.incrementAndGet()
            base.binding()
        }

        fun engine(run: (ScriptExecutionRequest) -> ScriptExecutionResult) = object : ScriptEngine {
            override fun execute(request: ScriptExecutionRequest): ScriptExecutionResult = run(request)
        }

        suspend fun start(
            engine: ScriptEngine,
            payload: JsonValue = JsonValue.obj("script" to JsonValue.text("1 + 2")),
            parentLimits: ScriptLimits? = null,
        ): RuntimeController {
            val handler = S321PtcRun(engine, store, registry, resolver, base.broker, parentLimits)
            val supervisor = TaskSupervisor(
                CoroutineScope(owner + Dispatchers.Default),
                base.ledger,
                LeaseManager(base.ledger, base.clock, "s321-ptc-test", Duration.ofSeconds(30)),
                HandlerRegistry(mapOf(kind to handler), completionSources = mapOf(kind to handler.completionSource)),
                base.clock,
                NoopLogger,
            )
            val controller = RuntimeController(base.ledger, supervisor, TaskIdSource { taskId }, base.clock, pollMillis = 20)
            controller.submit(TaskSubmission(kind, payload))
            return controller
        }

        suspend fun terminal(runtime: RuntimeController): RuntimeSnapshot = withTimeout(5_000) {
            requireNotNull(runtime.observeSnapshots(taskId).first { it?.state?.terminal == true && it.ownership.ownerId == null })
        }

        suspend fun approvals(snapshot: RuntimeSnapshot) =
            base.ledger.approvals(RuntimeTaskGeneration(taskId, snapshot.ownership.generation), null, 20)

        override fun close() {
            runBlocking { owner.cancelAndJoin() }
            db.close()
            base.close()
        }
    }

    private suspend fun assertFailure(fixture: Fixture, snapshot: RuntimeSnapshot, kind: ScriptFailureKind) {
        val receipt = requireNotNull(fixture.store.findReceipt(fixture.taskId, snapshot.ownership.generation))
        assertEquals(RuntimeState.FAILED, snapshot.state)
        assertEquals(kind, receipt.failure?.kind)
        assertEquals(snapshot.execution.businessFactId, receipt.factId)
        assertEquals(snapshot.execution.receipt, receipt.receipt)
        assertNull(receipt.result)
    }

    private fun addThenResult(request: ScriptExecutionRequest): ScriptExecutionResult {
        val arguments = JsonValue.obj("a" to JsonValue.integer(1), "b" to JsonValue.integer(2))
        return when (val call = request.tools.call(S316BuiltinToolCatalog.ADD, arguments)) {
            is ScriptToolResult.Fatal -> ScriptExecutionResult.Failure(call.kind, call.message, ScriptExecutionStats())
            else -> success(JsonValue.text("a".repeat(5_000)))
        }
    }

    private fun success(value: JsonValue) = ScriptExecutionResult.Success(value, ScriptExecutionStats(durationMillis = 1))
}
