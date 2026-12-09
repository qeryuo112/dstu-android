package com.deepstudent.app.environments

import com.deepstudent.features.environments.api.EnvironmentManager
import com.deepstudent.features.environments.api.EnvironmentPackagePlan
import com.deepstudent.features.environments.api.EnvironmentPackagePlans
import com.deepstudent.features.environments.api.EnvironmentPackageResult
import com.deepstudent.features.environments.api.EnvironmentSnapshot
import com.deepstudent.features.environments.api.EnvironmentTaskId
import com.deepstudent.features.environments.api.RootfsArchiveSource
import com.deepstudent.features.environments.api.RootfsManifest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LazyEnvironmentOwnerTest {
    @Test fun factoryIsLazyAndConcurrentOpenIsSingleAndCloseIsOnce() = runTest {
        var opens = 0
        var closes = 0
        val gate = CompletableDeferred<Unit>()
        val manager = TestEnvironmentManager()
        val owner = LazyEnvironmentOwner {
            opens++
            gate.await()
            OpenedEnvironment(manager) { closes++ }
        }
        assertFalse(owner.isInitialized)
        val first = async { owner.get() }
        val second = async { owner.get() }
        runCurrent()
        assertEquals(1, opens)
        gate.complete(Unit)
        assertSame(manager, first.await())
        assertSame(manager, second.await())
        assertTrue(owner.isInitialized)
        owner.close()
        owner.close()
        assertEquals(1, closes)
        try {
            owner.get()
            fail("closed owner must not reopen")
        } catch (_: IllegalStateException) { }
    }

    @Test fun coldToolProbesDoNotOpenUntilStoredEnvironmentExists() = runTest {
        var opens = 0
        var stored = false
        val gate = CompletableDeferred<Unit>()
        val manager = TestEnvironmentManager()
        val plans = TestPackagePlans()
        val owner = LazyEnvironmentOwner(hasStoredEnvironment = { stored }) {
            opens++
            gate.await()
            OpenedEnvironment(manager, null, plans) {}
        }
        assertNull(owner.console())
        assertNull(owner.packagePlans())
        assertEquals(0, opens)
        assertFalse(owner.isInitialized)
        stored = true
        val console = async { owner.console() }
        val packagePlans = async { owner.packagePlans() }
        runCurrent()
        assertEquals(1, opens)
        gate.complete(Unit)
        assertNull(console.await())
        assertSame(plans, packagePlans.await())
        assertNull(owner.console())
        assertSame(plans, owner.packagePlans())
        assertEquals(1, opens)
        assertTrue(owner.isInitialized)
    }

    @Test fun failedFactoryCanRetryAndClosingUnusedOwnerDoesNotOpenPlatform() = runTest {
        var attempts = 0
        val manager = TestEnvironmentManager()
        val owner = LazyEnvironmentOwner {
            if (attempts++ == 0) error("unavailable")
            OpenedEnvironment(manager) {}
        }
        try {
            owner.get()
            fail("first open fails")
        } catch (_: IllegalStateException) { }
        assertFalse(owner.isInitialized)
        assertSame(manager, owner.get())
        owner.close()
        val unused = LazyEnvironmentOwner { error("must remain lazy") }
        unused.close()
        assertFalse(unused.isInitialized)
    }
}

private class TestEnvironmentManager : EnvironmentManager {
    override val state = MutableStateFlow(EnvironmentSnapshot())
    override suspend fun installRootfs(manifest: RootfsManifest, source: RootfsArchiveSource): EnvironmentTaskId =
        error("no I/O in owner test")
    override suspend fun installPackage(recipeId: String): EnvironmentTaskId = error("no package mutation in owner test")
    override suspend fun retry(source: RootfsArchiveSource?): EnvironmentTaskId = error("no retry in owner test")
    override suspend fun cancel(taskId: EnvironmentTaskId) = Unit
}

private class TestPackagePlans : EnvironmentPackagePlans {
    override suspend fun planPackage(recipeId: String): EnvironmentPackagePlan = error("no package plan in owner test")
    override suspend fun installPlannedPackage(plan: EnvironmentPackagePlan): EnvironmentPackageResult =
        error("no package mutation in owner test")
}
