package com.deepstudent.services.providers.backend

import com.deepstudent.services.providers.api.CatalogModelKind
import com.deepstudent.services.providers.api.ConfirmedModelSettings
import com.deepstudent.services.providers.api.ModelCapabilities
import com.deepstudent.services.providers.api.ModelCatalogQuery
import com.deepstudent.services.providers.api.ModelCatalogResult
import com.deepstudent.services.providers.api.ModelParameters
import com.deepstudent.services.providers.api.ModelProfile
import com.deepstudent.services.providers.api.ModelRuntime
import com.deepstudent.services.providers.api.ModelWindow
import com.deepstudent.services.providers.api.ModelWindowSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class S314CapabilityDirectoryTest {
    private val directory = FrozenModelCapabilityDirectory()

    @Test
    fun frozenDirectoryRetainsSmallVerifiedWindowsAndVendorScopedRecords() {
        assertEquals(209, directory.recordCount)
        assertEquals("2026-10-05", directory.version)
        val qwen = directory.resolve(query("provider/qwen3.5-32b", "siliconflow")) as ModelCatalogResult.Ready
        assertEquals(ModelWindow(32_768, ModelWindowSource.REGISTRY), qwen.model.window)
        val other = directory.resolve(query("qwen3.5-32b", "unrelated"))
        assertTrue(other is ModelCatalogResult.ConfirmationRequired)
        val glm = directory.resolve(query("glm-4.5v")) as ModelCatalogResult.Ready
        assertEquals(ModelWindow(64_000, ModelWindowSource.REGISTRY), glm.model.window)
        assertTrue(glm.model.capabilities.images)
        assertTrue(glm.model.reasoning)
    }

    @Test
    fun unsupportedOrRuleOnlyModelsRequireExplicitConfirmation() {
        val unknown = query("my-local-model")
        val unconfirmed = directory.resolve(unknown) as ModelCatalogResult.ConfirmationRequired
        assertEquals(ModelWindow(100_000, ModelWindowSource.DEFAULT), unconfirmed.suggested)
        val patterned = directory.resolve(query("gpt-5.6-private-model")) as ModelCatalogResult.ConfirmationRequired
        assertEquals(ModelWindow(1_050_000, ModelWindowSource.RULE), patterned.suggested)
        val windowOnly = directory.resolve(unknown.copy(runtime = ModelRuntime(contextWindow = 40_000)))
        assertTrue(windowOnly is ModelCatalogResult.ConfirmationRequired)
        val supplied = unknown.copy(confirmed = ConfirmedModelSettings(40_000, ModelCapabilities(images = true)))
        val resolved = directory.resolve(supplied) as ModelCatalogResult.Ready
        assertEquals(ModelWindow(40_000, ModelWindowSource.USER), resolved.model.window)
        assertTrue(resolved.model.capabilities.images)
        assertEquals(28_608, resolved.model.inputBudget)
    }

    @Test
    fun theWindowCannotBeExceededByAnAdvisoryFloorOrInputOverride() {
        val query = query("fixture").copy(confirmed = ConfirmedModelSettings(10_000, ModelCapabilities()))
        assertTrue(directory.resolve(query) is ModelCatalogResult.BudgetExceeded)
        val configured = query.copy(runtime = ModelRuntime(parameters = ModelParameters(maxOutputTokens = 2_000)))
        val result = directory.resolve(configured) as ModelCatalogResult.Ready
        assertEquals(6_976, result.model.inputBudget)
        assertTrue(directory.resolve(configured.copy(inputTokenLimit = 6_977)) is ModelCatalogResult.BudgetExceeded)
        assertEquals(6_976, (directory.resolve(configured.copy(inputTokenLimit = 6_976)) as ModelCatalogResult.Ready).model.inputBudget)
    }

    @Test
    fun outputLimitIsDistinctFromTheMinimumReserve() {
        val base = query("fixture").copy(
            confirmed = ConfirmedModelSettings(8_192, ModelCapabilities()),
            runtime = ModelRuntime(maxTokensLimit = 512),
        )
        val result = directory.resolve(base) as ModelCatalogResult.Ready
        assertEquals(512, result.model.maxOutputTokens)
        assertEquals(1_024, result.model.reservedOutputTokens)
        assertEquals(6_144, result.model.inputBudget)
    }

    @Test
    fun modelKindsDoNotBorrowChatCapabilityAndDisabledRuntimeDoesNotResolve() {
        val base = query("deepseek-flash")
        assertTrue(directory.resolve(base) is ModelCatalogResult.Ready)
        assertTrue(directory.resolve(base.copy(kind = CatalogModelKind.ASR)) is ModelCatalogResult.ConfirmationRequired)
        assertEquals(ModelCatalogResult.Disabled, directory.resolve(base.copy(runtime = ModelRuntime(enabled = false))))
    }

    private fun query(model: String, scope: String? = null) =
        ModelCatalogQuery(ModelProfile("fixture", "vendor", model, providerScope = scope), ModelRuntime())
}
