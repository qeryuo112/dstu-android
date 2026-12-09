package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.runtime.tools.S318LoopFrames
import com.deepstudent.app.runtime.tools.s321ToolFrames
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.environments.api.EnvironmentCommandException
import com.deepstudent.features.environments.api.EnvironmentFailure
import com.deepstudent.features.environments.api.EnvironmentFailureCode
import com.deepstudent.features.environments.api.EnvironmentPackagePlan
import com.deepstudent.features.environments.api.EnvironmentPackagePlans
import com.deepstudent.features.environments.api.EnvironmentPackageResult
import com.deepstudent.features.environments.api.EnvironmentPackageTarget
import com.deepstudent.features.environments.api.EnvironmentTaskId
import com.deepstudent.features.environments.api.InstalledVersion
import com.deepstudent.features.environments.api.PackageKind
import com.deepstudent.features.environments.api.PackageReceipt
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class S326EnvironmentChatTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun planIsReadBeforeInstallApprovalAndDenialDoesNotInstall(): Unit = runBlocking {
        val owner = S326EnvironmentChatPort()
        deviceChat(
            folder.newFolder(),
            s321ToolFrames(PLAN_PACKAGE, git, "call-s326-plan"),
            s321ToolFrames(INSTALL_PACKAGE, git, "call-s326-install"),
            S318LoopFrames.stop(),
            packages = { owner },
        ).use { fixture ->
            val task = fixture.submit()
            val request = fixture.request(0)
            assertTrue(PLAN_PACKAGE in request.deviceToolNames())
            assertTrue(INSTALL_PACKAGE in request.deviceToolNames())
            assertEquals(setOf("recipe_id"), request.deviceProperties(PLAN_PACKAGE))
            assertEquals(setOf("recipe_id"), request.deviceProperties(INSTALL_PACKAGE))
            val read = fixture.ticket(task)
            assertTrue(fixture.broker.decide(read.address, true))
            val plan = fixture.request(1).deviceToolResult()
            assertEquals(JsonValue.text("git"), plan["recipeId"])
            assertEquals(JsonValue.array(listOf(JsonValue.text("git"))), plan["aptPackages"])
            assertEquals(JsonValue.integer(owner.planPackage("git").minimumFreeBytes), plan["minimumFreeBytes"])
            val ticket = fixture.ticket(task, read.address)
            assertEquals("LINUX", ticket.binding.target.value)
            assertEquals(0, ticket.binding.uid)
            assertEquals(read.binding.resource, ticket.binding.resource)
            assertTrue(ticket.binding.resource.value.startsWith("environment."))
            assertTrue(owner.submitted.isEmpty())
            assertTrue(fixture.broker.decide(ticket.address, false))
            assertEquals(JsonValue.text("DENIED"), fixture.request(2).deviceToolResult()["error"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertEquals(0, owner.starts.get())
            assertTrue(owner.submitted.isEmpty())
        }
    }

    @Test fun installApprovalUsesExactCapturedPlanAndReturnsMeasuredReceiptOnlyOnce(): Unit = runBlocking {
        val owner = S326EnvironmentChatPort()
        val selected = owner.planPackage("project-venv")
        deviceChat(
            folder.newFolder(),
            s321ToolFrames(INSTALL_PACKAGE, venv, "call-s326-install-first"),
            s321ToolFrames(INSTALL_PACKAGE, venv, "call-s326-install-again"),
            S318LoopFrames.stop(),
            packages = { owner },
        ).use { fixture ->
            val task = fixture.submit()
            val first = fixture.ticket(task)
            val review = checkNotNull(first.reviewText)
            val expected = listOf(
                selected.recipeId, selected.rootfsId, selected.generation, "UID 0", "UID $S326_OWNER_UID",
                selected.minimumFreeBytes.toString(), "python3-venv", "python3-pip", "requests==2.32.3",
            )
            assertTrue(expected.all(review::contains))
            assertEquals(0, owner.starts.get())
            assertTrue(fixture.broker.decide(first.address, true))
            val installed = fixture.request(1).deviceToolResult().deviceData()
            assertEquals(JsonValue.text("installed"), installed["status"])
            assertEquals(JsonValue.text(owner.environmentTask.value), installed["taskId"])
            assertEquals(JsonValue.parseObject(MEASURED_RECEIPT), installed["receipt"])
            assertEquals(listOf(selected), owner.submitted.toList())
            assertFalse(fixture.broker.decide(first.address, true))

            val second = fixture.ticket(task, first.address)
            assertNotEquals(first.address, second.address)
            assertTrue(fixture.broker.decide(second.address, true))
            val existing = fixture.request(2).deviceToolResult().deviceData()
            assertEquals(JsonValue.text("already_installed"), existing["status"])
            assertEquals(JsonValue.Null, existing["taskId"])
            assertEquals(installed["receipt"], existing["receipt"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertEquals(1, owner.starts.get())
            val events = fixture.logger.records.filter { it.event == "tools.environment" }
            assertEquals(setOf("installed", "already_installed"), events.map { (it.fields["result"] as JsonValue.Text).value }.toSet())
            assertEquals(owner.environmentTask.value, events.single { it.correlationId != null }.correlationId?.value)
            assertTrue(events.all { it.taskId == task && it.fields["category"] == JsonValue.text("LINUX") })
            assertTrue(
                events.none {
                    it.fields.canonical().contains(checkNotNull(selected.venvPath)) ||
                        it.fields.canonical().contains("3.11.99")
                },
            )
        }
    }

    @Test fun approvalOfAnOlderRootfsNeverReplansOrInstallsOnTheNewGeneration(): Unit = runBlocking {
        val owner = S326EnvironmentChatPort()
        val old = owner.planPackage("git")
        deviceChat(
            folder.newFolder(),
            s321ToolFrames(INSTALL_PACKAGE, git),
            S318LoopFrames.stop(),
            packages = { owner },
        ).use { fixture ->
            val task = fixture.submit()
            val ticket = fixture.ticket(task)
            owner.target = old.target.copy(generation = "generation-replaced")
            assertTrue(fixture.broker.decide(ticket.address, true))
            assertEquals(JsonValue.text("BINDING_CHANGED"), fixture.request(1).deviceToolResult()["error"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertEquals(listOf(old), owner.submitted.toList())
            assertEquals(0, owner.starts.get())
        }
    }

    @Test fun missingGuestGuidesToEnvironmentSetupAndDoesNotAdvertiseInstall(): Unit = runBlocking {
        val owner = S326EnvironmentChatPort(ready = false)
        deviceChat(
            folder.newFolder(),
            s321ToolFrames(PLAN_PACKAGE, git, "call-s326-missing-plan"),
            s321ToolFrames(INSTALL_PACKAGE, git, "call-s326-missing-install"),
            S318LoopFrames.stop(),
            packages = { owner },
        ).use { fixture ->
            val task = fixture.submit()
            val request = fixture.request(0)
            assertFalse(INSTALL_PACKAGE in request.deviceToolNames())
            val plan = request.deviceTools().single { it["name"] == JsonValue.text(PLAN_PACKAGE) }
            assertTrue((plan["description"] as JsonValue.Text).value.contains("「环境安装」"))
            val ticket = fixture.ticket(task)
            assertTrue(checkNotNull(ticket.reviewText).contains("「环境安装」"))
            assertTrue(fixture.broker.decide(ticket.address, true))
            assertEquals(JsonValue.text("TARGET_UNAVAILABLE"), fixture.request(1).deviceToolResult()["error"])
            assertEquals(JsonValue.text("TOOL_NOT_ADVERTISED"), fixture.request(2).deviceToolResult()["error"])
            assertEquals(RuntimeState.COMPLETED, fixture.terminal(task).state)
            assertTrue(owner.submitted.isEmpty())
        }
    }

    @Test fun cancelledInstallTicketCannotReachTheEnvironmentOwner(): Unit = runBlocking {
        val owner = S326EnvironmentChatPort()
        deviceChat(folder.newFolder(), s321ToolFrames(INSTALL_PACKAGE, git), packages = { owner }).use { fixture ->
            val task = fixture.submit()
            val ticket = fixture.ticket(task)
            fixture.cancel(task)
            assertEquals(RuntimeState.CANCELLED, fixture.terminal(task).state)
            assertFalse(fixture.broker.decide(ticket.address, true))
            assertTrue(owner.submitted.isEmpty())
        }
    }

    private companion object {
        val git = deviceArgs("recipe_id", "git")
        val venv = deviceArgs("recipe_id", "project-venv")
        const val MEASURED_RECEIPT = """{"recipeId":"project-venv","installedAt":"2026-12-09T12:00:00Z","versions":[
            {"name":"python3-venv","version":"3.11.99-1","source":"apt"},
            {"name":"python3-pip","version":"1:23.0-1","source":"apt"},
            {"name":"requests","version":"2.32.3","source":"pip"}]}"""
    }
}

internal const val PLAN_PACKAGE = "builtin-environment_package_plan"
internal const val INSTALL_PACKAGE = "builtin-environment_package_install"

private class S326EnvironmentChatPort(private val ready: Boolean = true) : EnvironmentPackagePlans {
    @Volatile var target = EnvironmentPackageTarget("synthetic-debian", "generation-s326")

    @Volatile private var receipt: PackageReceipt? = null
    val starts = AtomicInteger()
    val submitted = CopyOnWriteArrayList<EnvironmentPackagePlan>()
    val environmentTask = EnvironmentTaskId("env-s326-install-001")

    override suspend fun planPackage(recipeId: String): EnvironmentPackagePlan {
        if (!ready) reject("no ready environment")
        val git = recipeId == "git"
        check(git || recipeId == "project-venv")
        return EnvironmentPackagePlan(
            recipeId,
            target,
            if (git) PackageKind.APT else PackageKind.VENV_PIP,
            256L * 1024 * 1024,
            if (git) listOf("git") else listOf("python3-venv", "python3-pip"),
            if (git) emptyMap() else mapOf("requests" to "2.32.3"),
            if (git) null else "/root/projects/dstu/.venv",
            receipt?.takeIf { it.recipeId == recipeId },
        )
    }

    override suspend fun installPlannedPackage(plan: EnvironmentPackagePlan): EnvironmentPackageResult {
        submitted += plan
        if (plan.target != target) reject("guest changed")
        receipt?.let { return EnvironmentPackageResult.AlreadyInstalled(it) }
        check(plan.recipeId == "project-venv")
        starts.incrementAndGet()
        val measured = PackageReceipt(
            plan.recipeId,
            "2026-12-09T12:00:00Z",
            listOf(
                InstalledVersion("python3-venv", "3.11.99-1", "apt"),
                InstalledVersion("python3-pip", "1:23.0-1", "apt"),
                InstalledVersion("requests", "2.32.3", "pip"),
            ),
        )
        receipt = measured
        return EnvironmentPackageResult.Installed(environmentTask, measured)
    }

    private fun reject(message: String): Nothing =
        throw EnvironmentCommandException(EnvironmentFailure(EnvironmentFailureCode.CORRUPT_STATE, message, true))
}
