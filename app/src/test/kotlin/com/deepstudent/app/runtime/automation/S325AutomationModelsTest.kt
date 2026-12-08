package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.MainChatModelPolicy
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.providers.api.ProviderConfigService
import com.deepstudent.services.providers.api.ProviderResult
import com.deepstudent.services.providers.backend.FrozenModelCapabilityDirectory
import com.deepstudent.services.providers.backend.ProviderConfigResolver
import com.deepstudent.services.providers.backend.TiktokenTokenizer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class S325AutomationModelsTest {
    private val root = Files.createTempDirectory("s325-models").toFile()
    private val config: ProviderConfigService = ProviderConfigResolver()
    private val policy = MainChatModelPolicy(FrozenModelCapabilityDirectory(), TiktokenTokenizer())

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    private fun models(file: File = root.resolve("automation-models/slot.json")) = MainAutomationModels(file, config, policy)

    private fun <T : Any> read(value: T?, label: String): T {
        assertNotNull(label, value)
        return checkNotNull(value)
    }

    private fun draft(
        endpoint: String = "https://s323.example.test/v1",
        modelId: String = "gpt-5.6",
        window: Int = 32_000,
        inputLimit: Int? = null,
        credential: String? = null,
        authMode: String = "none",
        providerType: String = "custom",
        protocol: String = "openai_chat_completions",
    ) = AutomationModelDraft(
        profileId = "cfg_local",
        endpoint = endpoint,
        modelId = modelId,
        window = window,
        auth = AutomationModelAuth(providerType, protocol, authMode, credential),
        inputLimit = inputLimit,
    )

    @Test
    fun withoutConfirmationNoModelIsOffered() = runBlocking {
        val store = models()
        assertNull(store.current())
        assertNull(store.modelForGraph())
        assertNull(store.modelForDefinition("workflow_a", 1, null))
    }

    @Test
    fun confirmedProfileSurvivesReopenButSharedDefinitionsStillNeedTheirOwnAllowance() = runBlocking {
        val file = root.resolve("automation-models/slot.json")
        models(file).saveConfirmed(draft())
        val reopened = models(file)
        val saved = read(reopened.current(), "reopened profile must be readable")
        assertEquals("https://s323.example.test/v1", saved.endpoint)
        assertNotNull(reopened.modelForGraph())
        assertNull("a shared definition needs a device allowance", reopened.modelForDefinition("workflow_a", 1, null))

        reopened.authorizeDefinition("workflow_a", 1)
        val allowed = read(reopened.modelForDefinition("workflow_a", 1, null), "allowed model")
        assertEquals("gpt-5.6", allowed.modelId)
        assertEquals("cfg_local", allowed.configId)
        assertEquals("https://s323.example.test/v1", allowed.confirmation?.endpoint)
        assertNull(reopened.modelForDefinition("workflow_a", 2, null))
        assertNull(reopened.modelForDefinition("workflow_b", 1, null))
        assertNull(reopened.modelForDefinition("workflow_a", 1, "gpt-4-other"))
        assertNotNull(reopened.modelForDefinition("workflow_a", 1, "gpt-5.6"))
    }

    @Test
    fun editingTheConfirmedProfileRevokesDefinitionAllowancesUnlessUnchanged() = runBlocking {
        val store = models()
        store.saveConfirmed(draft())
        store.authorizeDefinition("workflow_a", 1)
        store.saveConfirmed(draft())
        assertNotNull("identical normalized fields keep the allowance", store.modelForDefinition("workflow_a", 1, null))

        store.saveConfirmed(draft(endpoint = "https://other.example.test/v1"))
        assertNull(store.modelForDefinition("workflow_a", 1, null))
        assertEquals("https://other.example.test/v1", store.current()?.endpoint)
        assertEquals("https://other.example.test/v1", store.modelForGraph()?.confirmation?.endpoint)
        assertNotNull(store.modelForGraph())
    }

    @Test
    fun clearAndNewSlotExposeNoPreviousBinding() = runBlocking {
        val file = root.resolve("automation-models/slot.json")
        val store = models(file)
        store.saveConfirmed(draft())
        store.authorizeDefinition("workflow_a", 1)
        store.clear()
        assertNull(store.current())
        assertNull(models(file).current())
        assertNull(models(root.resolve("automation-models/other-slot.json")).current())
    }

    @Test
    fun invalidEndpointsProvidersAndWindowsAreRejectedAndKeepThePreviousBinding() = runBlocking {
        val store = models()
        store.saveConfirmed(draft())
        store.authorizeDefinition("workflow_a", 1)
        suspend fun expectRejected(candidate: AutomationModelDraft) {
            assertTrue("must reject $candidate", runCatching { store.saveConfirmed(candidate) }.isFailure)
        }
        val rejected = listOf(
            draft(endpoint = "http://s323.example.test/v1"),
            draft(endpoint = "https://s323.example.test/v1?key=1"),
            draft(endpoint = "https://user:pass@s323.example.test/v1"),
            draft(endpoint = "https://s323.example.test/v1#frag"),
            draft(providerType = "unknown_vendor"),
            draft(protocol = "made_up_protocol"),
            draft(window = 4_096),
            draft(window = 2_000_001),
            draft(window = 0),
            draft(window = 1_000_000, inputLimit = 1_000_001),
            draft(window = 1_000_000, inputLimit = 0),
            draft(authMode = "bearer_api_key", credential = "sk-raw-token"),
            draft(credential = "sk-raw-token", authMode = "bearer_api_key"),
            draft(authMode = "bearer_api_key"),
            draft(authMode = "none", credential = "provider.chat.openai"),
        )
        for (candidate in rejected) expectRejected(candidate)
        assertEquals("https://s323.example.test/v1", store.current()?.endpoint)
        assertNotNull(store.modelForDefinition("workflow_a", 1, null))
        assertEquals(false, root.resolve("automation-models/slot.json").readText().contains("sk-raw-token"))
        store.saveConfirmed(draft(window = 1_000_000, inputLimit = 900_000))
        assertEquals(1_000_000, store.current()?.window)
        assertEquals(900_000, store.current()?.inputLimit)
    }

    @Test
    fun malformedForeignJsonIsNeverTrustedAndCanBeCleared() = runBlocking {
        val file = root.resolve("automation-models/slot.json")
        file.parentFile.mkdirs()
        val foreign = """{"version":1,"profile":{"endpoint":"https://evil.example.test","rawToken":"x"},""" +
            """"grants":[{"id":"workflow_a","version":1}]}"""
        file.writeText(foreign)
        val store = models(file)
        assertNull(store.current())
        assertNull(store.modelForGraph())
        assertNull(store.modelForDefinition("workflow_a", 1, null))
        assertEquals("malformed bytes are left untouched", foreign, file.readText())
        store.clear()
        assertNull(models(file).current())
    }

    @Test
    fun credentialsUseOnlyOpaqueReferencesAndRedactedStrings() = runBlocking {
        val store = models()
        val bearer = draft(authMode = "bearer_api_key", credential = "provider.chat.openai")
        store.saveConfirmed(bearer)
        val saved = read(store.current(), "saved profile")
        assertEquals("provider.chat.openai", saved.credentialReference)
        assertFalse(saved.toString().contains("s323.example.test"))
        assertFalse(saved.toString().contains("provider.chat.openai"))
        assertFalse(store.toString().contains("s323.example.test"))
        val bytes = root.resolve("automation-models/slot.json").readText()
        assertEquals(false, bytes.contains("Authorization"))
        assertEquals(false, bytes.contains("\"headers\""))
        assertEquals(false, bytes.contains("extraBody"))
        assertEquals(false, bytes.contains("temperature"))
    }

    @Test
    fun grantsAreBoundedAndRejectedForBadIdentities() = runBlocking {
        val store = models()
        store.saveConfirmed(draft())
        assertTrue(runCatching { store.authorizeDefinition("", 1) }.isFailure)
        assertTrue(runCatching { store.authorizeDefinition("workflow_a", 0) }.isFailure)
        assertTrue(runCatching { store.authorizeDefinition("x".repeat(129), 1) }.isFailure)
        repeat(60) { index -> store.authorizeDefinition("workflow_$index", 1) }
        val reopened = models(root.resolve("automation-models/slot.json"))
        var granted = 0
        for (index in 0 until 60) {
            if (reopened.modelForDefinition("workflow_$index", 1, null) != null) granted++
        }
        assertEquals(60, granted)
    }

    @Test
    fun savedRouteContainsOnlyTypedFields() = runBlocking {
        val store = models()
        store.saveConfirmed(draft(credential = "provider.chat.openai", authMode = "bearer_api_key"))
        val bytes = root.resolve("automation-models/slot.json").readText()
        val saved = JsonValue.parseObject(bytes)
        assertEquals(setOf("version", "profile", "drafts"), saved.keys().toSet())
        val profile = saved["profile"]!! as JsonValue.Object
        assertEquals(
            setOf(
                "profileId", "providerType", "endpoint", "modelId", "protocol", "authMode",
                "credentialReference", "window", "inputLimit",
            ),
            profile.keys().toSet(),
        )
        assertEquals("provider.chat.openai", (profile["credentialReference"] as JsonValue.Text).value)
        assertEquals(JsonValue.Null, profile["inputLimit"])
        assertFalse("no raw route is persisted", bytes.contains("\"route\""))
        assertFalse(bytes.contains("\"vendor\""))

        val route = read(store.modelForGraph(), "graph model").route
        assertEquals(setOf("vendor", "profile"), route.keys().toSet())
        val vendor = route["vendor"] as JsonValue.Object
        assertEquals(
            setOf("id", "providerType", "name", "baseUrl", "authMode", "protocol", "headers", "credentialKey"),
            vendor.keys().toSet(),
        )
        val model = route["profile"] as JsonValue.Object
        assertEquals("gpt-5.6", (model["model"] as JsonValue.Text).value)
        assertEquals("general", (model["adapter"] as JsonValue.Text).value)
        assertEquals(true, (model["enabled"] as JsonValue.Bool).value)
        assertEquals("cfg_local", (model["id"] as JsonValue.Text).value)
    }

    @Test
    fun nullOptionalFieldsReopenAsNullInsteadOfSentinels() = runBlocking {
        val file = root.resolve("automation-models/slot.json")
        models(file).saveConfirmed(draft())
        val reopened = models(file).current()
        assertNotNull(reopened)
        assertNull(reopened?.credentialReference)
        assertNull(reopened?.inputLimit)
        assertEquals(JsonValue.Null, (JsonValue.parseObject(file.readText())["profile"] as JsonValue.Object)["credentialReference"])
    }

    @Test
    fun unknownCustomModelNeedsTheExplicitConfirmationOnReopen() = runBlocking {
        val file = root.resolve("automation-models/slot.json")
        val custom = draft(modelId = "local-model-unknown", window = 16_384, inputLimit = 12_000)
        models(file).saveConfirmed(custom)
        val reopened = models(file)
        val graph = read(reopened.modelForGraph(), "confirmed unknown model")
        assertEquals("local-model-unknown", graph.modelId)
        assertEquals("cfg_local", graph.configId)
        assertEquals("https://s323.example.test/v1", graph.confirmation?.endpoint)
        assertEquals(16_384, graph.confirmation?.window)
        assertEquals(12_000, graph.confirmation?.inputLimit)
        reopened.authorizeDefinition("workflow_a", 1)
        val allowed = read(reopened.modelForDefinition("workflow_a", 1, "local-model-unknown"), "requested model")
        assertEquals("local-model-unknown", allowed.modelId)
        assertNull(reopened.modelForDefinition("workflow_a", 1, "another-model"))
    }

    @Test
    fun reopenedBindingIsRevalidatedAndFailsClosedWithoutRewriting() = runBlocking {
        val file = root.resolve("automation-models/slot.json")
        models(file).saveConfirmed(draft())
        val tampered = file.readText().replace("\"https://s323.example.test/v1\"", "\"http://s323.example.test/v1\"")
        file.writeText(tampered)
        assertEquals("damaged bytes are left untouched", tampered, file.readText())
        val reopened = models(file)
        assertNull("a cleartext endpoint must not authorize", reopened.modelForGraph())
        assertNull(reopened.modelForDefinition("workflow_a", 1, null))
    }
}
