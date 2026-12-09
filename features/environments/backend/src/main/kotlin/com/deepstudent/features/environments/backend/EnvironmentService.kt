package com.deepstudent.features.environments.backend

import com.deepstudent.features.environments.api.EnvironmentCommandException
import com.deepstudent.features.environments.api.EnvironmentFailure
import com.deepstudent.features.environments.api.EnvironmentFailureCode
import com.deepstudent.features.environments.api.EnvironmentManager
import com.deepstudent.features.environments.api.EnvironmentPackagePlan
import com.deepstudent.features.environments.api.EnvironmentPackagePlans
import com.deepstudent.features.environments.api.EnvironmentPackageResult
import com.deepstudent.features.environments.api.EnvironmentPhase
import com.deepstudent.features.environments.api.EnvironmentSnapshot
import com.deepstudent.features.environments.api.EnvironmentTaskId
import com.deepstudent.features.environments.api.PackageReceipt
import com.deepstudent.features.environments.api.PackageRecipeStatus
import com.deepstudent.features.environments.api.RootfsArchiveSource
import com.deepstudent.features.environments.api.RootfsManifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Process-owned jobs. Only the caller awaiting a planned installation owns its cancellation. */
class EnvironmentService(
    private val coordinator: EnvironmentCoordinator,
    initialJournal: EnvironmentJournal?,
    private val scope: CoroutineScope,
    private val newTaskId: () -> String = { UUID.randomUUID().toString() },
) : EnvironmentManager,
    EnvironmentPackagePlans {
    private class Operation(val id: EnvironmentTaskId, val planned: PlannedWait?) {
        lateinit var job: Job
    }

    private class PlannedWait(val recipeId: String) {
        val terminal = CompletableDeferred<PlannedTerminal>()
    }

    private data class PlannedTerminal(val snapshot: EnvironmentSnapshot, val receipt: PackageReceipt?)

    private val lock = Any()
    private var current: Operation? = null
    private val mutable = MutableStateFlow(restoredEnvironmentSnapshot(initialJournal))
    override val state: StateFlow<EnvironmentSnapshot> = mutable.asStateFlow()

    override suspend fun planPackage(recipeId: String): EnvironmentPackagePlan {
        currentCoroutineContext().ensureActive()
        return synchronized(lock) { planWhileIdle(recipeId) }
    }

    override suspend fun installPlannedPackage(plan: EnvironmentPackagePlan): EnvironmentPackageResult {
        currentCoroutineContext().ensureActive()
        val phase = EnvironmentPhase.INSTALLING_PACKAGE
        val operation = synchronized(lock) {
            val canonical = planWhileIdle(plan.recipeId)
            EnvironmentPackagePlanning.requireCanonical(canonical, plan)
            canonical.installedReceipt?.let {
                EnvironmentLog.event("package-plan-resolved", "result=already-installed")
                return EnvironmentPackageResult.AlreadyInstalled(it)
            }
            acceptLocked(phase, canonical.recipeId, PlannedWait(canonical.recipeId)) { task, update ->
                coordinator.installRecipe(task, canonical.recipeId, update, expectedTarget = canonical.target)
            }
        }
        return awaitPlannedInstallation(operation, phase)
    }

    override suspend fun installRootfs(manifest: RootfsManifest, source: RootfsArchiveSource): EnvironmentTaskId =
        start(EnvironmentPhase.VERIFYING) { task, update -> coordinator.installRootfs(task, manifest, source, update) }

    override suspend fun installPackage(recipeId: String): EnvironmentTaskId =
        start(EnvironmentPhase.INSTALLING_PACKAGE, recipeId) { task, update -> coordinator.installRecipe(task, recipeId, update) }

    override suspend fun retry(source: RootfsArchiveSource?): EnvironmentTaskId =
        start(EnvironmentPhase.VERIFYING) { task, update -> coordinator.retry(task, null, source, update) }

    override suspend fun cancel(taskId: EnvironmentTaskId) {
        val operation = synchronized(lock) { current?.takeIf { it.id == taskId } } ?: return
        cancelOperation(operation)
    }

    private suspend fun awaitPlannedInstallation(operation: Operation, phase: EnvironmentPhase): EnvironmentPackageResult {
        val terminal = checkNotNull(operation.planned).terminal
        try {
            currentCoroutineContext().ensureActive()
            launchAccepted(operation, phase)
            val result = terminal.await()
            currentCoroutineContext().ensureActive()
            return installedResult(operation.id, result)
        } catch (cancelled: CancellationException) {
            // Retain the accepted handle, never cancel whatever task happens to be current.
            withContext(NonCancellable) {
                cancelOperation(operation)
                terminal.await()
            }
            throw cancelled
        }
    }

    private fun installedResult(task: EnvironmentTaskId, terminal: PlannedTerminal): EnvironmentPackageResult.Installed {
        val snapshot = terminal.snapshot
        snapshot.failure?.let { throw EnvironmentCommandException(it) }
        val receipt = terminal.receipt
        if (snapshot.taskId != task || snapshot.phase != EnvironmentPhase.READY || receipt == null) {
            throw EnvironmentCommandException(
                EnvironmentFailure(
                    EnvironmentFailureCode.PACKAGE_INSTALL_FAILED,
                    "planned package did not produce a receipt",
                    true,
                ),
            )
        }
        return EnvironmentPackageResult.Installed(task, receipt)
    }

    private fun planWhileIdle(recipeId: String): EnvironmentPackagePlan {
        if (current != null) rejectBusy()
        return coordinator.packagePlan(recipeId, mutable.value)
    }

    private fun start(
        phase: EnvironmentPhase,
        recipeId: String? = null,
        block: suspend (EnvironmentTaskId, EnvironmentUpdate) -> EnvironmentJournal,
    ): EnvironmentTaskId {
        val operation = synchronized(lock) {
            if (current != null) rejectBusy()
            acceptLocked(phase, recipeId, block = block)
        }
        launchAccepted(operation, phase)
        return operation.id
    }

    private fun acceptLocked(
        phase: EnvironmentPhase,
        recipeId: String?,
        planned: PlannedWait? = null,
        block: suspend (EnvironmentTaskId, EnvironmentUpdate) -> EnvironmentJournal,
    ): Operation {
        scope.coroutineContext.ensureActive()
        val operation = Operation(EnvironmentTaskId(newTaskId()), planned)
        operation.job = scope.launch(start = CoroutineStart.LAZY) { execute(operation, block) }
        current = operation
        mutable.value = mutable.value.copy(
            phase = phase,
            runtime = mutable.value.runtime.copy(
                taskId = operation.id,
                failure = null,
                recoverable = false,
                recipes = mutable.value.recipes.map {
                    if (it.id == recipeId) it.copy(status = PackageRecipeStatus.INSTALLING) else it
                },
            ),
        )
        // A lazy job may be cancelled before its body is entered.
        operation.job.invokeOnCompletion { failure -> release(operation, failure = failure) }
        return operation
    }

    private fun launchAccepted(operation: Operation, phase: EnvironmentPhase) {
        EnvironmentLog.event("task-accepted", "task=${operation.id.value} phase=$phase")
        operation.job.start()
    }

    private suspend fun cancelOperation(operation: Operation) {
        EnvironmentLog.event("cancel-requested", "task=${operation.id.value}")
        operation.job.cancelAndJoin()
    }

    private suspend fun execute(operation: Operation, block: suspend (EnvironmentTaskId, EnvironmentUpdate) -> EnvironmentJournal) {
        var terminal: EnvironmentSnapshot? = null
        var receipt: PackageReceipt? = null
        try {
            val journal = block(operation.id) { journal, phase, progress ->
                val next = environmentSnapshot(journal, phase, progress, operation.id)
                if (phase.isRunning()) mutable.value = next else terminal = next
            }
            if (terminal?.phase == EnvironmentPhase.READY && journal.lastTaskId == operation.id.value) {
                receipt = operation.planned?.let { journal.receipts[it.recipeId] }
                    ?.let(EnvironmentPackagePlanning::receiptSnapshot)
            }
        } catch (cancelled: CancellationException) {
            terminal = terminal ?: cancelledSnapshot()
            throw cancelled
        } catch (failure: Exception) {
            terminal = failureSnapshot(failure)
            EnvironmentLog.failure("task-failed", failure, "task=${operation.id.value} code=${terminal.failure?.code}")
        } finally {
            release(operation, terminal, receipt)
        }
    }

    private fun release(
        operation: Operation,
        terminal: EnvironmentSnapshot? = null,
        receipt: PackageReceipt? = null,
        failure: Throwable? = null,
    ) {
        val snapshot = synchronized(lock) {
            if (current !== operation) return
            val next = terminal ?: if (failure is CancellationException) cancelledSnapshot() else failureSnapshot(failure)
            // Publish only once the slot is available. The private result cannot be overwritten by the next task.
            current = null
            mutable.value = next
            next
        }
        EnvironmentLog.event("task-released", "task=${operation.id.value} phase=${snapshot.phase}")
        operation.planned?.terminal?.complete(PlannedTerminal(snapshot, receipt))
    }

    private fun failureSnapshot(failure: Throwable?): EnvironmentSnapshot {
        val safe = (failure as? EnvironmentCommandException)?.failure?.let {
            it.copy(message = EnvironmentFailureMessages.forCode(it.code))
        } ?: EnvironmentFailure(EnvironmentFailureCode.UNKNOWN, "environment operation failed", true)
        return mutable.value.copy(
            phase = EnvironmentPhase.FAILED,
            runtime = mutable.value.runtime.copy(
                failure = safe,
                recoverable = safe.recoverable,
            ),
        )
    }

    private fun cancelledSnapshot(): EnvironmentSnapshot {
        val cancelled = EnvironmentFailure(EnvironmentFailureCode.CANCELLED, "environment operation was cancelled", true)
        return mutable.value.copy(
            phase = EnvironmentPhase.CANCELLED,
            runtime = mutable.value.runtime.copy(
                failure = cancelled,
                recoverable = true,
            ),
        )
    }

    private fun rejectBusy(): Nothing {
        EnvironmentLog.event("task-rejected", "code=BUSY")
        throw EnvironmentCommandException(EnvironmentFailure(EnvironmentFailureCode.BUSY, "another environment operation is running", true))
    }
}

private fun EnvironmentPhase.isRunning(): Boolean = this in setOf(
    EnvironmentPhase.VERIFYING,
    EnvironmentPhase.EXTRACTING,
    EnvironmentPhase.HEALTH_CHECKING,
    EnvironmentPhase.ACTIVATING,
    EnvironmentPhase.INSTALLING_PACKAGE,
)
