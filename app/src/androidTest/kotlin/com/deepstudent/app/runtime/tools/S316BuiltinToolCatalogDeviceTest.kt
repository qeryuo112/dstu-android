package com.deepstudent.app.runtime.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.backend.ToolRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class S316BuiltinToolCatalogDeviceTest {
    @Before
    fun isolatedTarget() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assertEquals("com.deepstudent.app.s2device", instrumentation.targetContext.packageName)
    }

    @Test
    fun descriptorsAndSchemasMatchTheAvailablePureTools(): Unit = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DstuApplication
        val runtime = app.runtime()
        val catalog = runtime.toolCatalog
        val sameRuntime = app.runtime()
        assertSame(runtime, sameRuntime)
        assertSame(catalog, sameRuntime.toolCatalog)
        assertFalse("The runtime catalog must not expose the mutable registry", catalog is ToolRegistry)

        val descriptors = catalog.snapshot()
        assertEquals(listOf("builtin-script_add", "builtin-script_echo"), descriptors.map { it.name })
        for (descriptor in descriptors) {
            assertEquals(descriptor, catalog.lookup(descriptor.name))
            assertEquals("script", descriptor.owner)
            assertEquals(1, descriptor.version)
            assertEquals(setOf(ToolTarget.APP), descriptor.policy.targets)
            assertEquals("script.pure", descriptor.policy.capability)
            assertEquals(ToolSensitivity.LOW, descriptor.policy.sensitivity)
            assertEquals(ToolAccess.NONE, descriptor.policy.access)
            assertEquals(ToolProvenance.LOCAL, descriptor.policy.provenance)
        }
        assertNull(catalog.lookup("builtin-script_missing"))

        val echoSchema = descriptors.single { it.name == S316BuiltinToolCatalog.ECHO }.input
        assertEquals(JsonValue.Object.EMPTY, echoSchema.json)
        assertTrue(echoSchema.accepts(JsonValue.Object.EMPTY))
        assertTrue(echoSchema.accepts(JsonValue.text("x")))
        val array = JsonValue.array(listOf(JsonValue.integer(1), JsonValue.Null))
        assertTrue(echoSchema.accepts(array))
        assertTrue(echoSchema.accepts(JsonValue.obj("nested" to array)))

        val addSchema = descriptors.single { it.name == S316BuiltinToolCatalog.ADD }.input
        val integerProperty = JsonValue.obj(
            "type" to JsonValue.text("integer"),
            "minimum" to JsonValue.Number.raw(Long.MIN_VALUE.toString()),
            "maximum" to JsonValue.Number.raw(Long.MAX_VALUE.toString()),
        )
        assertEquals(
            JsonValue.obj(
                "type" to JsonValue.text("object"),
                "properties" to JsonValue.obj("a" to integerProperty, "b" to integerProperty),
                "required" to JsonValue.array(listOf(JsonValue.text("a"), JsonValue.text("b"))),
                "additionalProperties" to JsonValue.bool(true),
            ),
            addSchema.json,
        )
        assertTrue(
            addSchema.accepts(
                JsonValue.obj(
                    "a" to JsonValue.integer(Long.MIN_VALUE),
                    "b" to JsonValue.integer(Long.MAX_VALUE),
                    "extra" to JsonValue.text("allowed"),
                ),
            ),
        )
    }

    @Test
    fun echoPreservesDataAndAddAcceptsSignedIntegers(): Unit = runBlocking {
        val echo = S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ECHO)
        val nonBmp = JsonValue.text("synthetic \uD83D\uDE80")
        val large = JsonValue.Number.raw("9007199254740993")
        val array = JsonValue.array(listOf(nonBmp, large, JsonValue.Null))
        val inputs = listOf(
            JsonValue.Object.EMPTY,
            nonBmp,
            large,
            JsonValue.integer(9007199254740993L),
            array,
            JsonValue.obj("nested" to array),
            JsonValue.Null,
        )
        for (input in inputs) {
            assertEquals(ToolHandlerResult.Success(input), echo.handle(input))
        }

        val add = S316BuiltinToolCatalog.handlerFor(S316BuiltinToolCatalog.ADD)
        val sum = add.handle(
            JsonValue.obj(
                "a" to JsonValue.integer(-2),
                "b" to JsonValue.integer(5),
                "extra" to JsonValue.text("ignored"),
            ),
        )
        assertEquals(ToolHandlerResult.Success(JsonValue.obj("sum" to JsonValue.integer(3))), sum)
    }

    @Test
    fun badParametersAndRegistrationFailWithoutAResult(): Unit = runBlocking<Unit> {
        val registry = S316BuiltinToolCatalog.registry()
        val descriptor = requireNotNull(registry.lookup(S316BuiltinToolCatalog.ADD))
        val add = S316BuiltinToolCatalog.handlerFor(descriptor.name)
        val invalid = listOf(
            JsonValue.obj("a" to JsonValue.integer(1)),
            JsonValue.obj("a" to JsonValue.Number.raw("1.5"), "b" to JsonValue.integer(2)),
            JsonValue.obj(
                "a" to JsonValue.Number.raw("9223372036854775808"),
                "b" to JsonValue.integer(1),
            ),
        )
        val failure = ToolHandlerResult.Failure("INVALID_ARGUMENTS")
        for (arguments in invalid) {
            assertFalse("add schema accepted $arguments", descriptor.input.accepts(arguments))
            assertEquals(failure, add.handle(arguments))
        }
        val overflow = JsonValue.obj("a" to JsonValue.integer(Long.MAX_VALUE), "b" to JsonValue.integer(1))
        assertTrue(descriptor.input.accepts(overflow))
        assertEquals(failure, add.handle(overflow))

        assertThrows(IllegalArgumentException::class.java) {
            registry.register(descriptor, add)
        }
        assertThrows(IllegalArgumentException::class.java) {
            S316BuiltinToolCatalog.handlerFor("builtin-script_missing")
        }
    }
}
