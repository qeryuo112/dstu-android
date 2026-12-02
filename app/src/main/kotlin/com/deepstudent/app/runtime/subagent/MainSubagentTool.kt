package com.deepstudent.app.runtime.subagent

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget

internal object MainSubagentTool {
    val descriptor = ToolDescriptor(
        name = "builtin-subagent_call",
        owner = "subagent",
        version = 1,
        description = "Ask a text-only child to summarize one task in the selected conversation. The child has no tools or file access.",
        input = ToolSchema.requiredTextObject(mapOf("task" to 1..4_000)) { _, task ->
            task.isNotBlank() && '\u0000' !in task && task.codePoints().noneMatch { it in 0xd800..0xdfff }
        },
        policy = ToolPolicy("subagent.call", setOf(ToolTarget.APP), ToolAccess.WRITE, ToolSensitivity.MEDIUM, ToolProvenance.LOCAL),
    )

    fun description(arguments: JsonValue): String? {
        if (!descriptor.input.accepts(arguments)) return null
        return ((arguments as JsonValue.Object)["task"] as JsonValue.Text).value
    }
}
