package com.deepstudent.app.runtime.skills

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.environments.MainEnvironmentFactory
import com.deepstudent.app.runtime.tools.S318FormalChatToolLoopFixture
import com.deepstudent.app.runtime.tools.S318LoopFrames
import com.deepstudent.app.runtime.tools.s318Request
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.app.runtime.tools.withS318FormalChat
import com.deepstudent.app.storage.AndroidOperationLogger
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.skills.api.SkillDependencyKind
import com.deepstudent.features.skills.api.SkillInstallationId
import com.deepstudent.features.skills.api.SkillPackageException
import com.deepstudent.features.skills.api.SkillPackageProblem
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_ARCHIVE
import com.deepstudent.features.skills.api.SkillPackageProblem.NOT_TRUSTED
import com.deepstudent.features.skills.api.SkillPackageProblem.STALE_SELECTION
import com.deepstudent.features.skills.api.SkillPackageProblem.UNSATISFIED_REQUIREMENTS
import com.deepstudent.features.skills.api.SkillTrust
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class S320FormalSkillsDeviceTest {
    @get:Rule val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
    private lateinit var app: DstuApplication

    @Before
    fun requireIsolatedApp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.deepstudent.app.s2device", context.packageName)
        app = DstuApplication.from(context)
    }

    @Test fun selectedTrustedBodyReachesActualRequest(): Unit = runBlocking(Dispatchers.IO) {
        val skills = app.agentSkills()
        val id = installationId()
        val zip = packageZip(SYNTHETIC_BODY)
        val environmentWasOpen = app.environmentResourcesInitialized
        val imported = skills.importZip(id, zip::inputStream)
        assertEquals(imported, skills.list().packages.single { it.key.installationId == id })
        assertEquals(imported, skills.inspect(id))
        assertEquals("Synthetic_S320", imported.manifest.name.value)
        assertTrue(imported.plan.satisfied)
        assertEquals(SkillTrust.UNTRUSTED, imported.trust)
        withS318FormalChat(app) {
            seedSession(sessionId)
            expectProblem(NOT_TRUSTED) { skills.select(sessionId, imported.key) }
            assertEquals(SkillTrust.TRUSTED, skills.setTrust(imported.key, true))
            try {
                skills.select(sessionId, imported.key)
                val peer = stopPeer()
                val model = model(peer)
                submit(model)
                val request = peer.s318Request(model)
                assertTrue(request.userContent().contains("<selected_skill>\n技能 &amp; &lt;说明&gt; 🧪\n</selected_skill>"))
                await(RuntimeState.COMPLETED)
                assertEquals(1, peer.requestCount)
                val saved = history()
                val user = saved.messages.single { it.role == "user" }
                val savedText = saved.blocks.single { it.messageId == user.id && it.type == "content" }.details.content
                assertEquals("Add the integer pairs", savedText)
                assertOtherSessionIsUnselected()
            } finally {
                skills.select(sessionId, null)
                skills.setTrust(imported.key, false)
            }
        }
        assertEquals(environmentWasOpen, app.environmentResourcesInitialized)
    }

    @Test fun missingRequiresReturnsPlanWithoutSendingBody(): Unit = runBlocking(Dispatchers.IO) {
        val skills = app.agentSkills()
        val id = installationId()
        val environmentWasOpen = app.environmentResourcesInitialized
        val zip = packageZip(SYNTHETIC_BODY, MISSING_REQUIRES)
        val key = skills.importZip(id, zip::inputStream).key
        assertEquals(SkillTrust.TRUSTED, skills.setTrust(key, true))
        try {
            val approved = skills.inspect(id)
            assertEquals(SkillTrust.TRUSTED, approved.trust)
            assertFalse(approved.plan.satisfied)
            assertEquals(listOf("s320-bin-a", "s320-bin-z"), approved.plan.missingBins.map { it.name })
            assertTrue(approved.plan.missingBins.all { it.kind == SkillDependencyKind.BIN })
            assertEquals(listOf("S320_ENV_A", "S320_ENV_Z"), approved.plan.environmentToConfigure)
            assertEquals(listOf("s320-python-a", "s320-python-z"), approved.plan.missingPythonPackages.map { it.name })
            assertTrue(approved.plan.missingPythonPackages.all { it.kind == SkillDependencyKind.PYTHON_PACKAGE })
            withS318FormalChat(app) {
                seedSession(sessionId)
                val peer = stopPeer()
                val model = model(peer)
                expectProblem(UNSATISFIED_REQUIREMENTS) {
                    skills.select(sessionId, key)
                    submit(model)
                }
                assertEquals(0, peer.requestCount)
                assertTrue(history().messages.isEmpty())
            }
        } finally {
            skills.setTrust(key, false)
        }
        assertEquals(environmentWasOpen, app.environmentResourcesInitialized)
    }

    @Test fun replacedOrRevokedSelectionCannotLeakBody(): Unit = runBlocking(Dispatchers.IO) {
        val skills = app.agentSkills()
        val id = installationId()
        val originalZip = packageZip(SYNTHETIC_BODY)
        val updatedZip = packageZip("更新后的技能。")
        val original = skills.importZip(id, originalZip::inputStream)
        assertEquals(SkillTrust.UNTRUSTED, original.trust)
        assertEquals(SkillTrust.TRUSTED, skills.setTrust(original.key, true))
        withS318FormalChat(app) {
            seedSession(sessionId)
            skills.select(sessionId, original.key)
            val copy = skills.importZip(installationId(), originalZip::inputStream)
            assertEquals(original.key.packageSha256, copy.key.packageSha256)
            assertEquals(SkillTrust.UNTRUSTED, copy.trust)
            expectProblem(NOT_TRUSTED) { skills.select(sessionId, copy.key) }
            expectProblem(INVALID_ARCHIVE) { skills.importZip(id) { "not a ZIP".byteInputStream() } }
            val preserved = skills.inspect(id)
            assertEquals(original.key, preserved.key)
            assertEquals(SkillTrust.TRUSTED, preserved.trust)

            val replacement = skills.importZip(id, updatedZip::inputStream)
            assertNotEquals(original.key, replacement.key)
            assertEquals(SkillTrust.UNTRUSTED, replacement.trust)
            expectProblem(STALE_SELECTION) { skills.select(sessionId, original.key) }
            assertRejectedBeforeProvider()
            skills.select(sessionId, null)
        }

        val current = skills.inspect(id).key
        withS318FormalChat(app) {
            seedSession(sessionId)
            assertEquals(SkillTrust.TRUSTED, skills.setTrust(current, true))
            skills.select(sessionId, current)
            assertEquals(SkillTrust.UNTRUSTED, skills.setTrust(current, false))
            expectProblem(NOT_TRUSTED) { skills.select(sessionId, current) }
            assertRejectedBeforeProvider()
            val storage = app.storage()
            val reopened = localSkillsForActiveStorage(
                storage.activeRoot,
                app.noBackupFilesDir,
                MainEnvironmentFactory.baseDirectory(app),
                AndroidOperationLogger,
            )
            assertEquals(SkillTrust.UNTRUSTED, reopened.inspect(id).trust)
            assertNull(reopened.selectedBody(sessionId))
            skills.select(sessionId, null)
        }
    }

    private suspend fun assertOtherSessionIsUnselected() = withS318FormalChat(app) {
        seedSession(sessionId)
        val peer = stopPeer()
        val model = model(peer)
        submit(model)
        val text = peer.s318Request(model).userContent()
        assertFalse(text.contains("<selected_skill>"))
        assertFalse(text.contains("技能"))
        await(RuntimeState.COMPLETED)
        assertEquals(1, peer.requestCount)
    }

    private suspend fun seedSession(id: String) {
        val now = Instant.now().toString()
        app.storage().chatRepository.save(ChatConversation(ChatSession(id, "general_chat", now, now), emptyList(), emptyList()))
    }

    private suspend fun S318FormalChatToolLoopFixture.assertRejectedBeforeProvider() {
        val peer = stopPeer()
        submit(model(peer))
        await(RuntimeState.FAILED)
        assertEquals(0, peer.requestCount)
        assertTrue(history().messages.isEmpty())
    }

    private fun S318FormalChatToolLoopFixture.stopPeer() = peer({ s318Sse(S318LoopFrames.stop()) })

    private fun installationId() = SkillInstallationId("s320-${UUID.randomUUID()}")

    private fun packageZip(body: String, requires: String? = null): File {
        val lines = mutableListOf("---", "name: Synthetic_S320", "description: Synthetic skill metadata")
        requires?.let { lines.add("requires: $it") }
        val manifest = (lines + listOf("---", "")).joinToString("\n") + body
        val root = temporary.newFolder()
        return S320SkillPackagesDeviceTestFixture(root).zip(
            "fixture.zip",
            "SKILL.md" to manifest.encodeToByteArray(),
            "_meta.json" to "{\"trusted\":true}".encodeToByteArray(),
        )
    }

    private fun JsonValue.Object.userContent(): String = (this["messages"] as JsonValue.Array).values.map { it as JsonValue.Object }
        .last { it["role"] == JsonValue.text("user") }.let { (it["content"] as JsonValue.Text).value }

    private suspend fun expectProblem(problem: SkillPackageProblem, run: suspend () -> Unit) {
        try {
            run()
        } catch (failure: SkillPackageException) {
            assertEquals(problem, failure.problem)
            return
        }
        throw AssertionError("expected skill problem $problem")
    }

    private companion object {
        const val SYNTHETIC_BODY = "技能 & <说明> 🧪"
        const val MISSING_REQUIRES = "{bins: [s320-bin-a, s320-bin-z], env: [S320_ENV_A, S320_ENV_Z], " +
            "python_packages: [s320-python-a, s320-python-z]}"
    }
}
