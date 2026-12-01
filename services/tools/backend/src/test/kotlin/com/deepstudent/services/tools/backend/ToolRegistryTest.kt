package com.deepstudent.services.tools.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRegistryTest {
    private val echo = descriptor("builtin-script_echo", ToolSchema.unrestricted())
    private val add = descriptor("builtin-script_add", ToolSchema.signedIntegerPair("a", "b"))
    private val handler = ToolHandler { arguments -> ToolHandlerResult.Success(arguments) }

    @Test
    fun snapshotSortsRegistrationsByName() {
        val registry = ToolRegistry()
        registry.register(add, handler)
        registry.register(echo, handler)
        assertEquals(listOf(echo.name, add.name).sorted(), registry.snapshot().map { it.name })
        assertEquals(echo.name, registry.lookup(echo.name)?.name)
    }

    @Test
    fun duplicateNameIsRejected() {
        val registry = ToolRegistry()
        registry.register(echo, handler)
        assertThrows(IllegalArgumentException::class.java) { registry.register(echo, handler) }
    }

    @Test
    fun invalidDescriptorMetadataIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            descriptor("bad name!", ToolSchema.unrestricted())
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolDescriptor("ok", "script", 0, "", ToolSchema.unrestricted(), policy())
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolDescriptor("ok", " ", 1, "", ToolSchema.unrestricted(), policy())
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolPolicy(" ", setOf(ToolTarget.APP), ToolAccess.NONE, ToolSensitivity.LOW, ToolProvenance.LOCAL)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolPolicy("script.pure", emptySet(), ToolAccess.NONE, ToolSensitivity.LOW, ToolProvenance.LOCAL)
        }
    }

    @Test
    fun mutableTargetSetCannotBeInjected() {
        val targets = mutableSetOf(ToolTarget.APP)
        val policy = ToolPolicy("script.pure", targets, ToolAccess.NONE, ToolSensitivity.LOW, ToolProvenance.LOCAL)
        targets.clear()
        assertEquals(setOf(ToolTarget.APP), policy.targets)
        targets.add(ToolTarget.APP)
        assertEquals(setOf(ToolTarget.APP), policy.targets)
    }

    @Test
    fun unregisterOnlyAcceptsTheCurrentHandle() {
        val registry = ToolRegistry()
        val oldHandle = registry.register(echo, handler)
        assertTrue(registry.unregister(oldHandle))
        assertNull(registry.lookup(echo.name))
        assertNull(registry.find(echo.name))
        assertFalse(registry.isCurrent(oldHandle))

        val newHandle = registry.register(echo, handler)
        assertFalse(registry.unregister(oldHandle))
        assertNotNull(registry.find(echo.name))
        assertTrue(registry.isCurrent(newHandle))
        assertTrue(registry.unregister(newHandle))
        assertNull(registry.find(echo.name))
    }

    @Test
    fun snapshotKeepsTheEntriesItHeld() {
        val registry = ToolRegistry()
        val echoHandle = registry.register(echo, handler)
        registry.register(add, handler)
        val before = registry.snapshot()
        registry.unregister(echoHandle)
        assertEquals(listOf(echo.name, add.name).sorted(), before.map { it.name })
        assertEquals(listOf(add.name), registry.snapshot().map { it.name })
    }

    @Test
    fun entryHandlerRunsThroughTheDispatcherPort() = runBlocking {
        val registry = ToolRegistry()
        val arguments = JsonValue.obj("value" to JsonValue.integer(7))
        registry.register(echo, ToolHandler { input -> ToolHandlerResult.Success(input) })
        val entry = registry.find(echo.name)
        assertNotNull(entry)
        assertTrue(registry.isCurrent(entry!!.handle))
        assertEquals(ToolHandlerResult.Success(arguments), entry.handler.handle(arguments))
    }

    private fun descriptor(name: String, schema: ToolSchema) = ToolDescriptor(name, "script", 1, "test tool", schema, policy())

    private fun policy() = ToolPolicy(
        "script.pure",
        setOf(ToolTarget.APP),
        ToolAccess.NONE,
        ToolSensitivity.LOW,
        ToolProvenance.LOCAL,
    )
}
