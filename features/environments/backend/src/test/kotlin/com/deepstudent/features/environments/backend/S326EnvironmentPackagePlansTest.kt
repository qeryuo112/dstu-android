package com.deepstudent.features.environments.backend

import com.deepstudent.features.environments.api.EnvironmentCommandException
import com.deepstudent.features.environments.api.EnvironmentFailureCode
import com.deepstudent.features.environments.api.EnvironmentPackageResult
import com.deepstudent.features.environments.api.EnvironmentPhase
import com.deepstudent.features.environments.api.PackageKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class S326EnvironmentPackagePlansTest {
    @Test fun readyVenvPlanShowsPinnedGuestRecipeWithoutStartingAnInstaller() = runTest {
        val initial = readyJournal()
        val f = EnvironmentFixture(initial)
        val service = EnvironmentService(f.coordinator(), initial, this)

        val plan = service.planPackage("project-venv")

        assertEquals("project-venv", plan.recipeId)
        assertEquals(testManifest.id, plan.rootfsId)
        assertEquals(initial.activeGeneration, plan.generation)
        assertEquals(PackageKind.VENV_PIP, plan.kind)
        assertEquals(256L * 1024 * 1024, plan.minimumFreeBytes)
        assertEquals(listOf("python3-venv", "python3-pip"), plan.aptPackages)
        assertEquals(mapOf("requests" to "2.32.3"), plan.pipRequirements)
        assertEquals("/root/projects/dstu/.venv", plan.venvPath)
        assertNull(plan.installedReceipt)
        assertEquals(0, f.packageCalls)
        assertTrue(f.store.writes.isEmpty())
    }

    @Test fun unknownRecipeIsRejectedWithoutAnInstall() = runTest {
        val initial = readyJournal()
        val f = EnvironmentFixture(initial)
        val service = EnvironmentService(f.coordinator(), initial, this)

        assertRejected(EnvironmentFailureCode.PACKAGE_INSTALL_FAILED) { service.planPackage("not-a-recipe") }

        assertEquals(0, f.packageCalls)
        assertTrue(f.store.writes.isEmpty())
    }

    @Test fun planningWithoutAReadyGuestDoesNotProvisionOne() = runTest {
        val f = EnvironmentFixture()
        val service = EnvironmentService(f.coordinator(), null, this)

        assertRejected(EnvironmentFailureCode.CORRUPT_STATE) { service.planPackage("git") }

        assertEquals(0, f.packageCalls)
        assertTrue(f.store.writes.isEmpty())
        assertTrue(f.counts.isEmpty())
    }

    @Test fun replacingTheGuestInvalidatesAnOtherwiseMatchingPlan() = runTest {
        val initial = readyJournal().copy(receipts = emptyMap())
        val f = EnvironmentFixture(initial)
        val service = EnvironmentService(f.coordinator(), initial, this)
        val oldPlan = service.planPackage("git")
        service.installRootfs(testManifest, unreadSource)
        runCurrent()
        assertEquals(EnvironmentPhase.READY, service.state.value.phase)
        assertNotEquals(oldPlan.generation, service.state.value.activeGeneration)
        val writesAfterReplacement = f.store.writes.size

        assertRejected(EnvironmentFailureCode.CORRUPT_STATE) { service.installPlannedPackage(oldPlan) }

        assertEquals(0, f.packageCalls)
        assertEquals(writesAfterReplacement, f.store.writes.size)
    }

    @Test fun matchingRecipeIdDoesNotAuthorizeForgedPackagesOrPaths() = runTest {
        val initial = readyJournal()
        val f = EnvironmentFixture(initial)
        val service = EnvironmentService(f.coordinator(), initial, this)
        val git = service.planPackage("git")
        val venv = service.planPackage("project-venv")

        assertRejected(EnvironmentFailureCode.CORRUPT_STATE) {
            service.installPlannedPackage(git.copy(aptPackages = listOf("unapproved-package")))
        }
        assertRejected(EnvironmentFailureCode.CORRUPT_STATE) {
            service.installPlannedPackage(venv.copy(venvPath = "/root/unapproved-venv"))
        }

        assertEquals(0, f.packageCalls)
        assertTrue(f.store.writes.isEmpty())
    }

    @Test fun gitReturnsItsDurableMeasuredReceiptAndDoesNotInstallTwice() = runTest {
        val initial = readyJournal().copy(receipts = emptyMap())
        val f = EnvironmentFixture(initial)
        val service = EnvironmentService(f.coordinator(), initial, this)
        val plan = service.planPackage("git")

        val result = service.installPlannedPackage(plan) as EnvironmentPackageResult.Installed

        assertEquals(gitReceipt(), result.receipt)
        assertEquals(result.receipt, f.store.value?.receipts?.get("git"))
        assertEquals(result.taskId.value, f.store.value?.lastTaskId)
        assertNull(f.store.value?.pendingRecipeId)
        assertEquals(EnvironmentPhase.READY, service.state.value.phase)
        assertEquals(result.taskId, service.state.value.taskId)
        val fresh = service.planPackage("git")
        assertEquals(result.receipt, fresh.installedReceipt)
        assertEquals(EnvironmentPackageResult.AlreadyInstalled(result.receipt), service.installPlannedPackage(fresh))
        assertEquals(1, f.packageCalls)
    }

    @Test fun timedOutCallerJoinsOnlyItsOwnCleanupBeforeTheNextUiTask() = runTest {
        val initial = readyJournal().copy(receipts = emptyMap())
        val f = EnvironmentFixture(initial)
        val service = EnvironmentService(f.coordinator(), initial, this)
        val cleaningUp = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        f.packageEffect = {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleaningUp.complete(Unit)
                    finishCleanup.await()
                }
            }
        }
        val plan = service.planPackage("git")
        val waiting = async { runCatching { withTimeout(1_000) { service.installPlannedPackage(plan) } } }
        try {
            runCurrent()
            val ownedTask = requireNotNull(service.state.value.taskId)
            assertEquals(1, f.packageCalls)

            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(cleaningUp.isCompleted)
            assertFalse(waiting.isCompleted)
            assertEquals(ownedTask, service.state.value.taskId)
            assertRejected(EnvironmentFailureCode.BUSY) { service.installRootfs(testManifest, unreadSource) }

            finishCleanup.complete(Unit)
            assertTrue(waiting.await().exceptionOrNull() is TimeoutCancellationException)
            assertEquals(ownedTask, service.state.value.taskId)
            assertEquals(EnvironmentPhase.CANCELLED, service.state.value.phase)
            assertEquals(EnvironmentFailureCode.CANCELLED, f.store.value?.failure?.code)
            assertTrue(f.store.value?.receipts?.isEmpty() == true)

            val uiTask = service.installRootfs(testManifest, unreadSource)
            runCurrent()
            assertNotEquals(ownedTask, uiTask)
            assertEquals(uiTask, service.state.value.taskId)
            assertEquals(EnvironmentPhase.READY, service.state.value.phase)
            assertEquals(uiTask.value, f.store.value?.lastTaskId)
            assertEquals(1, f.packageCalls)
        } finally {
            finishCleanup.complete(Unit)
        }
    }

    private suspend fun assertRejected(code: EnvironmentFailureCode, block: suspend () -> Unit) {
        try {
            block()
            fail("expected failure $code")
        } catch (rejected: EnvironmentCommandException) {
            assertEquals(code, rejected.failure.code)
        }
    }
}
