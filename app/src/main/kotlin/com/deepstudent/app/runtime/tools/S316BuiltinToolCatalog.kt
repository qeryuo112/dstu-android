package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.script.MinimalScriptTools
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.script.api.ScriptToolResult
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.backend.ToolRegistry

/** Factory for the two no-I/O S1 script tools registered in the runtime catalog. */
internal object S316BuiltinToolCatalog {
    const val ECHO: String = "builtin-script_echo"
    const val ADD: String = "builtin-script_add"

    private const val OWNER = "script"
    private const val CAPABILITY = "script.pure"

    fun descriptors(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = ECHO,
            owner = OWNER,
            version = 1,
            description = "Echo the supplied JSON value",
            input = ToolSchema.unrestricted(),
            policy = policy(),
        ),
        ToolDescriptor(
            name = ADD,
            owner = OWNER,
            version = 1,
            description = "Add two signed 64-bit integers",
            input = ToolSchema.signedIntegerPair("a", "b"),
            policy = policy(),
        ),
    )

    fun descriptor(name: String): ToolDescriptor = descriptors().firstOrNull { it.name == name }
        ?: throw IllegalArgumentException("not a builtin script tool: $name")

    fun registry(): ToolRegistry = ToolRegistry().apply {
        descriptors().forEach { descriptor -> register(descriptor, handlerFor(descriptor.name)) }
    }

    fun handlerFor(name: String): ToolHandler = when (name) {
        ECHO, ADD -> ToolHandler { arguments -> adapt(MinimalScriptTools.call(name, arguments)) }
        else -> throw IllegalArgumentException("not a builtin script tool: $name")
    }

    private fun policy() = ToolPolicy(
        capability = CAPABILITY,
        targets = setOf(ToolTarget.APP),
        access = ToolAccess.NONE,
        sensitivity = ToolSensitivity.LOW,
        provenance = ToolProvenance.LOCAL,
    )

    private fun adapt(result: ScriptToolResult): ToolHandlerResult = when (result) {
        is ScriptToolResult.Success -> ToolHandlerResult.Success(result.value)
        is ScriptToolResult.Failure -> ToolHandlerResult.Failure(result.code)
        is ScriptToolResult.Fatal -> ToolHandlerResult.Failure(result.kind.name)
    }
}
