package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.environments.api.EnvironmentPhase
import com.deepstudent.features.environments.api.PackageRecipeStatus
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class S326WiredEnvironmentDeviceTest {
    private val fixture = S326WiredToolDeviceFixture()
    private val app get() = fixture.app

    @Before fun setUp() = fixture.start()

    @After fun tearDown() = fixture.close()

    @Test fun realGitPlanDenialLeavesGuestUnchanged(): Unit = runBlocking {
        val environment = app.environments()
        val before = environment.state.value
        assertEquals(EnvironmentPhase.READY, before.phase)
        assertEquals(PackageRecipeStatus.READY_TO_INSTALL, before.recipes.single { it.id == "git" }.status)
        withS318FormalChat(app) {
            val peer = peer({ packageCall(PLAN, "git") }, { packageCall(INSTALL, "git") }, { s318Sse(s326FinalFrames) })
            val model = model(peer)
            submit(model)
            peer.s326Request(model, PLAN)
            val planTicket = ticket(target = "LINUX", uid = 0)
            assertTrue(approve(planTicket))
            val plan = peer.s326Request(model, INSTALL).s326ToolResult(PLAN)
            assertEquals(JsonValue.text("git"), plan["recipeId"])
            assertEquals(JsonValue.text(checkNotNull(before.activeGeneration)), plan["generation"])
            assertEquals(JsonValue.text(checkNotNull(before.rootfsId)), plan["rootfsId"])
            assertEquals(JsonValue.array(listOf(JsonValue.text("git"))), plan["aptPackages"])
            assertEquals(JsonValue.integer(256L * 1024L * 1024L), plan["minimumFreeBytes"])
            assertEquals(JsonValue.Null, plan["installedReceipt"])
            val install = ticket(after = planTicket.address, target = "LINUX", uid = 0)
            assertEquals(planTicket.binding.resource, install.binding.resource)
            assertTrue(checkNotNull(install.reviewText).contains("APT：git"))
            assertEquals(before, environment.state.value)
            assertTrue(deny(install))
            assertEquals(JsonValue.text("DENIED"), peer.s326Request(model, INSTALL).s326ToolResult(INSTALL)["error"])
            val owner = await(RuntimeState.COMPLETED)
            assertApprovalRows(owner, planTicket to RuntimeApprovalState.APPROVED, install to RuntimeApprovalState.DENIED)
            assertEquals(listOf("${planTicket.address.id.value}.start"), authorizedIds(owner))
            assertFalse(approve(install))
            assertEquals(before, environment.state.value)
            s326Proof("stage=recipe-denied recipe=git unchanged=true task=${owner.taskId.value}")
        }
    }

    @Test fun approvedAptGitReturnsMeasuredReceipt(): Unit = runBlocking { install("git", listOf("git")) }

    @Test fun approvedProjectVenvReturnsMeasuredReceipt(): Unit = runBlocking {
        install("project-venv", listOf("python3-venv", "python3-pip", "requests==2.32.3"))
    }

    private suspend fun install(recipe: String, reviewPackages: List<String>) {
        val environment = app.environments()
        val before = environment.state.value
        assertEquals(EnvironmentPhase.READY, before.phase)
        assertEquals(PackageRecipeStatus.READY_TO_INSTALL, before.recipes.single { it.id == recipe }.status)
        withS318FormalChat(app) {
            val peer = peer({ packageCall(INSTALL, recipe) }, { s318Sse(s326FinalFrames) })
            val model = model(peer)
            submit(model)
            peer.s326Request(model, INSTALL)
            val install = ticket(target = "LINUX", uid = 0)
            val review = checkNotNull(install.reviewText)
            val expected =
                listOf(recipe, checkNotNull(before.rootfsId), checkNotNull(before.activeGeneration), "UID 0", "UID ${Process.myUid()}")
            assertTrue((expected + reviewPackages).all(review::contains))
            assertEquals(before, environment.state.value)
            assertTrue(approve(install))
            val after = withTimeout(295_000) { environment.state.first { it.failure != null || it.lastReceipt?.recipeId == recipe } }
            assertEquals(after.failure?.code?.name, EnvironmentPhase.READY, after.phase)
            val payload = peer.s326Request(model, INSTALL).s326ToolResult(INSTALL)
            assertEquals(JsonValue.text("external"), payload["provenance"])
            val data = payload["data"] as JsonValue.Object
            assertEquals(JsonValue.text("installed"), data["status"])
            assertEquals(JsonValue.text(checkNotNull(after.taskId).value), data["taskId"])
            val receipt = data["receipt"] as JsonValue.Object
            assertEquals(JsonValue.text(recipe), receipt["recipeId"])
            val actual = (receipt["versions"] as JsonValue.Array).values.map { it as JsonValue.Object }
            val measured = checkNotNull(after.lastReceipt)
            assertEquals(measured.installedAt, receipt.s326Text("installedAt"))
            assertEquals(
                measured.versions.map { listOf(it.name, it.version, it.source) },
                actual.map {
                    listOf(it.s326Text("name"), it.s326Text("version"), it.s326Text("source"))
                },
            )
            assertTrue(
                measured.versions.any {
                    if (recipe == "git") {
                        it.name == "git" && it.source == "apt" && it.version.isNotBlank()
                    } else {
                        it.name == "requests" && it.version == "2.32.3" && it.source == "venv"
                    }
                },
            )
            assertEquals(PackageRecipeStatus.INSTALLED, after.recipes.single { it.id == recipe }.status)
            assertEquals(before.activeGeneration, after.activeGeneration)
            val owner = await(RuntimeState.COMPLETED)
            assertApprovalRows(owner, install to RuntimeApprovalState.APPROVED)
            assertEquals(listOf("${install.address.id.value}.start"), authorizedIds(owner))
            assertEquals(payload, history().blocks.single { it.storage.toolCallId == INSTALL }.details.toolOutput)
            assertFalse(approve(install))
            val version = measured.versions.single { it.name == if (recipe == "git") "git" else "requests" }.version
            s326Proof(
                "stage=recipe-installed recipe=$recipe version=$version task=${owner.taskId.value} environment_task=${after.taskId?.value}",
            )
        }
    }

    private fun packageCall(tool: String, recipe: String) = s318Sse(s326ToolCall(tool, "recipe_id", recipe, tool))

    private companion object {
        const val PLAN = "builtin-environment_package_plan"
        const val INSTALL = "builtin-environment_package_install"
    }
}
