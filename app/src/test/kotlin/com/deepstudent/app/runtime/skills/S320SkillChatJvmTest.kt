package com.deepstudent.app.runtime.skills

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.environments.data.readInstalledEnvironmentReceipts
import com.deepstudent.features.skills.api.SkillDependencyInventory
import com.deepstudent.features.skills.api.SkillPackageProblem.INVALID_SESSION
import com.deepstudent.features.skills.api.SkillPackageProblem.INVENTORY_UNAVAILABLE
import com.deepstudent.features.skills.api.SkillPackageProblem.NOT_TRUSTED
import com.deepstudent.features.skills.api.SkillTrust
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class S320SkillChatJvmTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun selectedTrustedBodyReachesOnlyItsActualRequestWithoutChangingHistoryOrTools() = runBlocking {
        val fixture = S320LocalSkillsFixtures(folder.root)
        val skills = fixture.owner()
        val base = MainChatTurnSource { _, _ -> MainChatTurnFeatures(projectInstructions = PROJECT_RULES) }
        withS320JvmChat(folder.root, MainSkillChatSource(base, skills)) {
            val host = MainSkillHost(skills, repository)
            seed(SESSION)
            val zip = fixture.zip(bodyText = SKILL_TEXT)
            val key = host.importZip(fixture.first, zip::inputStream).key
            host.setTrust(key, true)
            host.select(SESSION, key)

            val selected = send(SESSION)
            assertTrue(selected.userText.contains("<selected_skill>\n技能 &amp; &lt;说明&gt; 🧪\n</selected_skill>"))
            assertTrue(selected.systemText.contains(PROJECT_RULES))
            assertEquals(S320_PROMPT, userTextInHistory(SESSION))
            val other = send(OTHER_SESSION)
            assertFalse(other.userText.contains("<selected_skill>"))
            assertFalse(other.userText.contains("技能"))
            assertEquals(other.tools, selected.tools)
        }
    }

    @Test
    fun invalidMissingOrDeletedSessionCannotSelectApprovedPackage() = runBlocking {
        val fixture = S320LocalSkillsFixtures(folder.root)
        val skills = fixture.owner()
        withS320JvmChat(folder.root, MainSkillChatSource(emptyTurn, skills)) {
            val host = MainSkillHost(skills, repository)
            val key = host.importZip(fixture.first, fixture.zip()::inputStream).key
            host.setTrust(key, true)
            expectSkillProblem(INVALID_SESSION) { host.select("../not-a-session", key) }
            expectSkillProblem(INVALID_SESSION) { host.select(SESSION, key) }
            seed(SESSION)
            markDeleted(SESSION)
            expectSkillProblem(INVALID_SESSION) { host.select(SESSION, key) }
            assertNull(skills.selectedBody(SESSION))
        }
    }

    @Test
    fun revokedSelectionFailsBeforeDispatchAndReopenedOwnerHasNoSelection() = runBlocking {
        val fixture = S320LocalSkillsFixtures(folder.root)
        val skills = fixture.owner()
        withS320JvmChat(folder.root, MainSkillChatSource(emptyTurn, skills)) {
            val host = MainSkillHost(skills, repository)
            seed(SESSION)
            val key = host.importZip(fixture.first, fixture.zip(bodyText = SKILL_TEXT)::inputStream).key
            host.setTrust(key, true)
            host.select(SESSION, key)
            host.setTrust(key, false)
            expectSkillProblem(NOT_TRUSTED) { host.select(SESSION, key) }
            assertEquals(RuntimeState.FAILED, attempt(SESSION))
            assertEquals(0, requests)
            assertNull(userTextInHistory(SESSION))
        }
        val reopened = fixture.owner()
        withS320JvmChat(folder.root, MainSkillChatSource(emptyTurn, reopened)) {
            val host = MainSkillHost(reopened, repository)
            assertEquals(SkillTrust.UNTRUSTED, host.inspect(fixture.first).trust)
            assertFalse(send(SESSION).userText.contains("<selected_skill>"))
            assertEquals(1, requests)
        }
    }

    @Test
    fun corruptJournalFailsClosedAtSkillMetadataBoundary() = runBlocking {
        val base = folder.newFolder("environments")
        val file = base.resolve("state/environment.json")
        check(checkNotNull(file.parentFile).mkdirs())
        file.writeText("not an environment journal")
        val fixture = S320LocalSkillsFixtures(folder.root)
        val imported = fixture.owner().importZip(fixture.first, fixture.zip()::inputStream)
        val owner = fixture.owner(readInventory = {
            readInstalledEnvironmentReceipts(base)
            SkillDependencyInventory { _, _ -> false }
        })
        expectSkillProblem(INVENTORY_UNAVAILABLE) { owner.inspect(imported.key.installationId) }
        assertEquals("not an environment journal", file.readText())
    }

    private companion object {
        const val SESSION = "sess_s320_selected"
        const val OTHER_SESSION = "sess_s320_other"
        const val PROJECT_RULES = "Existing project rules"
        const val SKILL_TEXT = "技能 & <说明> 🧪"
        val emptyTurn = MainChatTurnSource { _, _ -> MainChatTurnFeatures.EMPTY }
    }
}
