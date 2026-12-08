package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.app.runtime.goal.S323GoalFixture
import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.app.scheduling.automation.ui.MainAutomationWorkspacePort
import com.deepstudent.core.common.error.DstuErrorKind
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.workflow.api.AutomationAction
import com.deepstudent.features.workflow.api.AutomationDraft
import com.deepstudent.features.workflow.api.AutomationRun
import com.deepstudent.features.workflow.api.AutomationRunStatus
import com.deepstudent.features.workflow.api.AutomationSchedule
import com.deepstudent.features.workflow.api.AutomationScheduleKind
import com.deepstudent.platform.background.scheduling.OccurrenceNo
import com.deepstudent.platform.background.scheduling.ScheduledWorkRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The production adapter against the real MISTAKES file database, the real scheduler and the real chat
 * runtime: no fake port stands in for the panel's data path. Replay peers keep every byte on this host.
 */
class S325AutomationWorkspaceAdapterTest {

    /** Saving and switching the local binding never grants a definition version by itself. */
    @Test
    fun confirmingTheLocalBindingGrantsNothingAndReadsBackWhatWasStored(): Unit = runBlocking {
        withHost(listOf(s323Text("不应被请求"))) { adapter ->
            val created = adapter.port.create(s325NotifyDraft(name = "无模型提醒"))
            assertNull(adapter.port.currentModel())
            assertFalse(adapter.port.isAuthorized(created.id, created.version))

            val saved = s325ModelDraft()
            adapter.port.confirmModel(saved)
            val stored = requireNotNull(adapter.port.currentModel())
            assertEquals(saved.modelId, stored.modelId)
            assertEquals(saved.endpoint, stored.endpoint)

            val agent = adapter.port.create(s325AgentTurnDraft("适配器正文", null))
            assertFalse("confirming a model must not authorize any version", adapter.port.isAuthorized(agent.id, agent.version))
            assertTrue(adapter.port.list().any { it.id == agent.id })
            assertEquals(0, adapter.fixture.network.requests)
            assertTrue(adapter.port.listRuns(agent.id).isEmpty())

            // Clearing drops only the local alias; definitions stay and stay unauthorized.
            adapter.port.clearModel()
            assertNull(adapter.port.currentModel())
            assertFalse(adapter.port.isAuthorized(agent.id, agent.version))
            assertTrue("definitions survive a cleared binding", adapter.port.list().any { it.id == agent.id })
        }
    }

    /**
     * A stale page must not grant a version that already moved, and the accepted version grants exactly once:
     * an edited definition needs a fresh grant, and the older number is never revived.
     */
    @Test
    fun aStaleAuthorizeWritesNoGrantAndTheCurrentVersionIsGrantedExactlyOnce(): Unit = runBlocking {
        withHost(listOf(s323Text("不应被请求"))) { adapter ->
            adapter.port.confirmModel(s325ModelDraft())
            val created = adapter.port.create(s325AgentTurnDraft("原始正文", null))
            val edited = adapter.port.update(created.id, created.version, s325AgentTurnDraft("编辑后的正文", null))
            assertNotEquals(created.version, edited.version)

            val stale = runCatching { adapter.port.authorize(created.id, created.version) }
            assertEquals(DstuErrorKind.CONFLICT, (stale.exceptionOrNull() as? DstuException)?.error?.kind)
            assertFalse("a conflict must not grant the newer version", adapter.port.isAuthorized(created.id, edited.version))
            assertFalse(adapter.port.isAuthorized(created.id, created.version))
            assertEquals("a refused grant never touches the provider", 0, adapter.fixture.network.requests)

            adapter.port.authorize(created.id, edited.version)
            assertTrue(adapter.port.isAuthorized(created.id, edited.version))
            assertFalse("the old version is never revived", adapter.port.isAuthorized(created.id, created.version))
            // Read back through the model owner itself, not through the adapter's own answer.
            assertNotNull(adapter.host.actors.models.modelForDefinition(created.id, edited.version, null))
            assertNull(adapter.host.actors.models.modelForDefinition(created.id, created.version, null))
            assertTrue("the grant registers the real wake", adapter.host.wakeups.enqueued.isNotEmpty())
            assertEquals(0, adapter.fixture.network.requests)
            assertTrue(adapter.host.schedules.listRuns(created.id).isEmpty())
        }
    }

    /** A definition that is not an agent turn has no version allowance at all. */
    @Test
    fun authorizeRefusesANotifyDefinitionAndMissingIdentities(): Unit = runBlocking {
        withHost(listOf(s323Text("不应被请求"))) { adapter ->
            adapter.port.confirmModel(s325ModelDraft())
            val notify = adapter.port.create(s325NotifyDraft(name = "仅提醒"))
            val refused = runCatching { adapter.port.authorize(notify.id, notify.version) }
            assertEquals(DstuErrorKind.VALIDATION, (refused.exceptionOrNull() as? DstuException)?.error?.kind)
            assertFalse(adapter.port.isAuthorized(notify.id, notify.version))

            val missing = runCatching { adapter.port.authorize("auto_missing", 1) }
            assertEquals(DstuErrorKind.NOT_FOUND, (missing.exceptionOrNull() as? DstuException)?.error?.kind)
        }
    }

    /**
     * A manual start hands back the real run id and keeps running after the caller's page goes away; only the
     * explicit cancel of that same id settles it, and it stops the live attempt.
     */
    @Test
    fun manualStartKeepsRunningAfterTheCallerLeavesAndOnlyExplicitCancelStopsIt(): Unit = runBlocking {
        val held = ProviderReplayReply.sse(
            listOf("""{"choices":[{"delta":{"content":"部分内容"},"finish_reason":null}]}"""),
            keepOpen = true,
        )
        withHost(listOf(held)) { adapter ->
            adapter.port.confirmModel(s325ModelDraft())
            val created = adapter.port.create(s325AgentTurnDraft("持续正文", null))
            adapter.port.authorize(created.id, created.version)

            val caller = launch(Dispatchers.Default) { adapter.port.runNow(created.id, created.version) }
            val running = awaitRun(adapter, created.id) { it.status == AutomationRunStatus.RUNNING }
            // The page is gone: the coroutine that asked for the run is cancelled.
            caller.cancelAndJoin()

            withTimeout(30_000) { adapter.peers.single().captured() }
            assertEquals(
                "the durable attempt survives the caller",
                AutomationRunStatus.RUNNING,
                adapter.host.schedules.listRuns(created.id).single().status,
            )
            assertEquals(1, adapter.host.schedules.listRuns(created.id).size)

            assertTrue(adapter.port.cancel(running.id))
            val cancelled = awaitRun(adapter, created.id) { it.status == AutomationRunStatus.CANCELLED }
            assertEquals(running.id, cancelled.id)
            assertTrue("the live provider connection must close", adapter.peers.single().disconnected())
            assertEquals("the explicit cancel stops the one live turn", 1, adapter.fixture.network.requests)
        }
    }

    @Test
    fun closingTheAutomationOwnerInterruptsTheSameManualRunWithoutAReceipt(): Unit = runBlocking {
        val held = ProviderReplayReply.sse(
            listOf("""{"choices":[{"delta":{"content":"持续连接"},"finish_reason":null}]}"""),
            keepOpen = true,
        )
        withHost(listOf(held)) { adapter ->
            adapter.port.confirmModel(s325ModelDraft())
            val created = adapter.port.create(s325AgentTurnDraft("关闭 owner", null))
            adapter.port.authorize(created.id, created.version)

            val peer = adapter.peers.single()
            val runId = withTimeout(30_000) { adapter.host.schedules.startNow(created.id, created.version) }
            peer.captured()
            assertEquals(AutomationRunStatus.RUNNING, adapter.port.listRuns(created.id).single().status)

            withTimeout(30_000) { adapter.ownerJob.cancelAndJoin() }

            val finished = adapter.port.listRuns(created.id).single()
            assertEquals(runId, finished.id)
            assertEquals("owner shutdown must settle the durable attempt", AutomationRunStatus.ERROR, finished.status)
            assertEquals("AUTOMATION_INTERRUPTED", finished.delivery.error)
            assertTrue("the live provider connection must close", peer.disconnected())
            assertEquals(1, adapter.fixture.network.requests)
            assertTrue(finished.delivery.markers.isEmpty())
            assertTrue(adapter.host.wakeups.enqueued.none { (id, _) -> id.value.startsWith("a325.receipt.") })
            assertTrue(adapter.host.shown.isEmpty())
        }
    }

    @Test
    fun ownerShutdownBeforeTheActionStartsDoesNotLeaveARunningAttempt(): Unit = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val threadOccupied = CompletableDeferred<Unit>()
            val releaseThread = CountDownLatch(1)
            dispatcher.executor.execute {
                threadOccupied.complete(Unit)
                releaseThread.await(45, TimeUnit.SECONDS)
            }
            try {
                withTimeout(30_000) { threadOccupied.await() }
                withHost(emptyList(), ownerDispatcher = dispatcher) { adapter ->
                    val id = try {
                        adapter.port.confirmModel(s325ModelDraft())
                        val definition = adapter.port.create(s325AgentTurnDraft("等待执行时关闭", null))
                        adapter.port.authorize(definition.id, definition.version)
                        val runId = withTimeout(30_000) { adapter.host.schedules.startNow(definition.id, definition.version) }
                        assertEquals(AutomationRunStatus.RUNNING, adapter.port.listRuns(definition.id).single().status)
                        assertEquals(1, adapter.ownerJob.children.count())
                        adapter.ownerJob.cancel()
                        definition.id to runId
                    } finally {
                        releaseThread.countDown()
                    }
                    withTimeout(30_000) { adapter.ownerJob.join() }
                    val settled = adapter.port.listRuns(id.first).single()
                    assertEquals(id.second, settled.id)
                    assertEquals("the queued claim must settle before the owner exits", AutomationRunStatus.ERROR, settled.status)
                    assertEquals("AUTOMATION_INTERRUPTED", settled.delivery.error)
                    assertEquals(0, adapter.fixture.network.requests)
                    assertTrue(adapter.host.wakeups.enqueued.none { (key, _) -> key.value.startsWith("a325.receipt.") })
                }
            } finally {
                releaseThread.countDown()
            }
        }
    }

    @Test
    fun aManualRunRegistersItsReceiptAfterThePageLeaves(): Unit = runBlocking {
        val responseHeld = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        withHost(
            listOf(s323Text("S325_MANUAL_RECEIPT")),
            beforeProviderResponse = {
                responseHeld.complete(Unit)
                releaseResponse.await()
            },
        ) { adapter ->
            adapter.port.confirmModel(s325ModelDraft())
            val created = adapter.port.create(s325AgentTurnDraft("离开页面后完成", null))
            adapter.port.authorize(created.id, created.version)

            val started = CompletableDeferred<String>()
            val caller = launch {
                adapter.port.runNow(created.id, created.version)
                started.complete(adapter.port.listRuns(created.id).single().id)
                awaitCancellation()
            }
            try {
                withTimeout(30_000) { responseHeld.await() }
                val runId = withTimeout(30_000) { started.await() }
                caller.cancelAndJoin()
                val stillRunning = adapter.port.listRuns(created.id).single()
                assertEquals(runId, stillRunning.id)
                assertEquals(AutomationRunStatus.RUNNING, stillRunning.status)
                assertTrue(adapter.host.wakeups.enqueued.none { (id, _) -> id.value.startsWith("a325.receipt.") })

                val action = adapter.ownerJob.children.single()
                releaseResponse.complete(Unit)
                withTimeout(30_000) { action.join() }
                val settled = adapter.port.listRuns(created.id).single()
                assertEquals(runId, settled.id)
                assertEquals(AutomationRunStatus.SUCCESS, settled.status)
                assertEquals(listOf("notification_pending"), settled.delivery.markers)
                val (key, at) = adapter.host.wakeups.enqueued.single { (id, _) -> id.value.startsWith("a325.receipt.") }
                val executionKey = adapter.host.schedules.scheduleId(created.id).value
                assertEquals("a325.receipt." + executionKey.removePrefix("a325."), key.value)
                assertTrue(adapter.host.shown.isEmpty())
                val wake = ScheduledWorkRequest(key, OccurrenceNo.positive(at.toEpochMilli()))
                adapter.host.schedules.runWorker(wake)
                adapter.host.schedules.runWorker(wake)

                val delivered = adapter.port.listRuns(created.id).single()
                assertEquals(runId, delivered.id)
                assertEquals(listOf("notification"), delivered.delivery.markers)
                assertEquals(1, adapter.host.shown.size)
                assertEquals("receipt delivery must not request the provider again", 1, adapter.fixture.network.requests)
            } finally {
                releaseResponse.complete(Unit)
                caller.cancelAndJoin()
            }
        }
    }

    /** A version the device never allowed starts nothing: no run row, no provider request, no new wake. */
    @Test
    fun startNowRefusesAnUnallowedVersionWithoutWritingAnything(): Unit = runBlocking {
        withHost(listOf(s323Text("不应被请求"))) { adapter ->
            adapter.port.confirmModel(s325ModelDraft())
            val created = adapter.port.create(s325AgentTurnDraft("无许可正文", null))
            val wakesBefore = adapter.host.wakeups.enqueued.size

            val failure = runCatching { adapter.port.runNow(created.id, created.version) }
            assertEquals("WORKFLOW_AGENT_MODEL_REQUIRED", (failure.exceptionOrNull() as? DstuException)?.error?.code)
            assertTrue(adapter.host.schedules.listRuns(created.id).isEmpty())
            assertEquals(0, adapter.fixture.network.requests)
            assertEquals("no wake is registered for an unadmitted agent version", wakesBefore, adapter.host.wakeups.enqueued.size)
        }
    }

    /** A stale version and an already running definition both refuse before any second claim. */
    @Test
    fun startNowRefusesAStaleVersionAndAnAlreadyActiveRun(): Unit = runBlocking {
        val held = ProviderReplayReply.sse(
            listOf("""{"choices":[{"delta":{"content":"占用中"},"finish_reason":null}]}"""),
            keepOpen = true,
        )
        withHost(listOf(held)) { adapter ->
            adapter.port.confirmModel(s325ModelDraft())
            val created = adapter.port.create(s325AgentTurnDraft("占用正文", null))
            adapter.port.authorize(created.id, created.version)

            val stale = runCatching { adapter.port.runNow(created.id, created.version + 1) }
            assertEquals(DstuErrorKind.CONFLICT, (stale.exceptionOrNull() as? DstuException)?.error?.kind)
            assertTrue(adapter.host.schedules.listRuns(created.id).isEmpty())

            adapter.port.runNow(created.id, created.version)
            val running = awaitRun(adapter, created.id) { it.status == AutomationRunStatus.RUNNING }
            val second = runCatching { adapter.port.runNow(created.id, created.version) }
            assertEquals(
                "AUTOMATION_RUN_ALREADY_ACTIVE",
                (second.exceptionOrNull() as? DstuException)?.error?.code,
            )
            assertEquals("one durable run only", 1, adapter.host.schedules.listRuns(created.id).size)
            assertEquals(running.id, adapter.host.schedules.listRuns(created.id).single().id)
            adapter.port.cancel(running.id)
        }
    }

    /** Enable/disable is the real versioned toggle, not a save: the returned definition carries the bump. */
    @Test
    fun enableAndDisableReturnTheRealToggleThroughTheAdapter(): Unit = runBlocking {
        withHost(listOf(s323Text("不应被请求"))) { adapter ->
            val created = adapter.port.create(s325NotifyDraft(name = "启停"))
            val disabled = adapter.port.setEnabled(created.id, created.version, false)
            assertFalse(disabled.draft.enabled)
            assertEquals(created.version + 1, disabled.version)
            assertEquals(disabled, adapter.host.schedules.list().single { it.id == created.id })
            val enabled = adapter.port.setEnabled(created.id, disabled.version, true)
            assertTrue(enabled.draft.enabled)
            assertEquals(adapter.host.schedules.list().single { it.id == created.id }, enabled)
        }
    }

    private fun s325NotifyDraft(name: String): AutomationDraft = AutomationDraft(
        name = name,
        schedule = AutomationSchedule(AutomationScheduleKind.DAILY, time = "07:00", timezone = "Asia/Shanghai"),
        prompt = "合成提醒正文",
        enabled = true,
        action = AutomationAction.NOTIFY,
    )

    private suspend fun awaitRun(adapter: AdapterHost, id: String, matches: (AutomationRun) -> Boolean): AutomationRun =
        withTimeout(30_000) {
            while (true) {
                adapter.host.schedules.listRuns(id).firstOrNull(matches)?.let { return@withTimeout it }
                delay(20)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    private suspend fun <T> withHost(
        replies: List<ProviderReplayReply>,
        beforeProviderResponse: suspend (Int) -> Unit = {},
        ownerDispatcher: CoroutineDispatcher = Dispatchers.Default,
        run: suspend (AdapterHost) -> T,
    ): T {
        val root = Files.createTempDirectory("s325-adapter-chat").toFile()
        try {
            return withS323GoalRuntime(
                root,
                replies,
                seedIfEmpty = false,
                beforeProviderResponse = beforeProviderResponse,
            ) { fixture, peers ->
                val dataRoot = root.resolve("automation").apply { check(mkdir()) }
                val ownerJob = SupervisorJob()
                val host = S325AutomationHost(
                    dataRoot,
                    S325Clock(s325Slot()),
                    java.time.ZoneId.of("Asia/Shanghai"),
                    s325AutomationModels(dataRoot.resolve("automation-models/slot.json")),
                    MainAutomationAgent(fixture.ports.generation),
                    CoroutineScope(ownerJob + ownerDispatcher),
                )
                try {
                    run(AdapterHost(host, fixture, peers, ownerJob))
                } finally {
                    ownerJob.cancelAndJoin()
                    host.close()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

/** The production adapter over the same host owner, plus the replay peers this host captured. */
private class AdapterHost(
    val host: S325AutomationHost,
    val fixture: S323GoalFixture,
    val peers: List<ProviderReplayPeer>,
    val ownerJob: Job,
) {
    val port = MainAutomationWorkspacePort(
        schedules = { host.schedules },
        models = { host.actors.models },
        logger = NoopLogger,
    )
}
