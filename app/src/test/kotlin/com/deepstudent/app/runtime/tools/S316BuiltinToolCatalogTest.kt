package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolCatalog
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class S316BuiltinToolCatalogTest {
    @Test
    fun descriptorsDeclareScriptOwnershipAndPurePolicy() {
        val descriptors = S316BuiltinToolCatalog.descriptors()
        assertEquals(listOf(S316BuiltinToolCatalog.ECHO, S316BuiltinToolCatalog.ADD), descriptors.map { it.name })
        for (descriptor in descriptors) {
            assertEquals("script", descriptor.owner)
            assertEquals(1, descriptor.version)
            assertEquals(ToolTarget.APP, descriptor.policy.targets.single())
            assertEquals(ToolAccess.NONE, descriptor.policy.access)
            assertEquals(ToolSensitivity.LOW, descriptor.policy.sensitivity)
            assertEquals(ToolProvenance.LOCAL, descriptor.policy.provenance)
            assertEquals("script.pure", descriptor.policy.capability)
        }
    }

    @Test
    fun echoSchemaIsTheUnrestrictedEmptyObject() {
        val descriptor = S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ECHO)
        assertEquals(JsonValue.Object.EMPTY, descriptor.input.json)
        assertTrue(descriptor.input.accepts(JsonValue.Object.EMPTY))
        assertTrue(descriptor.input.accepts(JsonValue.text("x")))
    }

    @Test
    fun addSchemaRequiresTwoSignedIntegerProperties() {
        val schema = S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD).input
        assertEquals(
            JsonValue.obj(
                "type" to JsonValue.text("object"),
                "properties" to JsonValue.obj(
                    "a" to integerProperty(),
                    "b" to integerProperty(),
                ),
                "required" to JsonValue.array(listOf(JsonValue.text("a"), JsonValue.text("b"))),
                "additionalProperties" to JsonValue.bool(true),
            ),
            schema.json,
        )
        assertTrue(schema.accepts(JsonValue.obj("a" to JsonValue.integer(-2), "b" to JsonValue.integer(5))))
        assertTrue(
            schema.accepts(
                JsonValue.obj(
                    "a" to JsonValue.integer(-2),
                    "b" to JsonValue.integer(5),
                    "extra" to JsonValue.text("allowed"),
                ),
            ),
        )
        assertFalse(schema.accepts(JsonValue.obj("a" to JsonValue.integer(-2))))
        assertFalse(schema.accepts(JsonValue.obj("a" to JsonValue.integer(1), "b" to JsonValue.Number.raw("1.5"))))
        assertFalse(
            schema.accepts(
                JsonValue.obj(
                    "a" to JsonValue.integer(1),
                    "b" to JsonValue.Number.raw("9223372036854775808"),
                ),
            ),
        )
        assertFalse(schema.accepts(JsonValue.Null))
    }

    @Test
    fun echoPassesJsonValuesThroughUnchanged() = runBlocking {
        val handler = S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ECHO)
        val large = JsonValue.Number.raw("9007199254740993")
        val inputs = listOf(
            JsonValue.Object.EMPTY,
            large,
            JsonValue.integer(9007199254740993L),
            JsonValue.array(listOf(JsonValue.integer(1), JsonValue.Null)),
            JsonValue.Null,
        )
        for (input in inputs) {
            assertEquals(ToolHandlerResult.Success(input), handler.handle(input))
        }
    }

    @Test
    fun addSumsTwoSignedIntegersAndAllowsExtraKeys() = runBlocking {
        val handler = S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ADD)
        val sum = handler.handle(
            JsonValue.obj(
                "a" to JsonValue.integer(-2),
                "b" to JsonValue.integer(5),
                "extra" to JsonValue.text("ignored"),
            ),
        )
        assertEquals(ToolHandlerResult.Success(JsonValue.obj("sum" to JsonValue.integer(3))), sum)
    }

    @Test
    fun addRejectsMissingNonIntegerAndOutOfRangeArguments() = runBlocking {
        val handler = S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ADD)
        val invalid = listOf(
            JsonValue.obj("a" to JsonValue.integer(1)),
            JsonValue.obj("a" to JsonValue.Number.raw("1.5"), "b" to JsonValue.integer(2)),
            JsonValue.obj(
                "a" to JsonValue.Number.raw("9223372036854775808"),
                "b" to JsonValue.integer(1),
            ),
        )
        for (arguments in invalid) {
            assertEquals(ToolHandlerResult.Failure("INVALID_ARGUMENTS"), handler.handle(arguments))
        }
        val overflow = handler.handle(
            JsonValue.obj("a" to JsonValue.integer(Long.MAX_VALUE), "b" to JsonValue.integer(1)),
        )
        assertEquals(ToolHandlerResult.Failure("INVALID_ARGUMENTS"), overflow)
    }

    @Test
    fun registryExposesInventoryDescriptionsOnly() {
        val registry: ToolRegistry = S316BuiltinToolCatalog.registry()
        assertEquals(S316BuiltinToolCatalog.descriptors().sortedBy { it.name }, registry.snapshot())
        assertEquals(
            S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD),
            registry.lookup(S316BuiltinToolCatalog.ADD),
        )
        assertNull(registry.lookup("builtin-script_missing"))
        assertEquals(setOf("lookup", "snapshot"), ToolCatalog::class.java.declaredMethods.map { it.name }.toSet())
        assertThrows(IllegalArgumentException::class.java) {
            registry.register(S316BuiltinToolCatalog.descriptor(S316BuiltinToolCatalog.ADD)) { _ ->
                ToolHandlerResult.Success(JsonValue.Null)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            S316BuiltinToolCatalog.handlerFor("builtin-script_missing")
        }
    }

    private fun integerProperty() = JsonValue.obj(
        "type" to JsonValue.text("integer"),
        "minimum" to JsonValue.Number.raw(Long.MIN_VALUE.toString()),
        "maximum" to JsonValue.Number.raw(Long.MAX_VALUE.toString()),
    )
}
