package com.deepstudent.app.runtime

import com.deepstudent.services.tools.api.ToolCatalog
import com.deepstudent.services.tools.backend.ToolRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

class S316RuntimeCatalogWiringTest {
    @Test
    fun exposesCatalogWithoutARegistryGetter() {
        val methods = MainRuntimeResources::class.java.methods
        val getter = methods.firstOrNull { it.name == "getToolCatalog" && it.parameterCount == 0 }
        assertNotNull("MainRuntimeResources must expose getToolCatalog()", getter)
        assertEquals(ToolCatalog::class.java, getter?.returnType)
        assertFalse(
            "MainRuntimeResources must not expose a ToolRegistry getter",
            methods.any {
                it.name.startsWith("get") && it.parameterCount == 0 && it.returnType == ToolRegistry::class.java
            },
        )
    }
}
