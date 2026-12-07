package com.deepstudent.app.runtime.tools

import com.deepstudent.app.runtime.agent.MainChatTurnFeatures
import com.deepstudent.app.runtime.agent.MainChatTurnSource
import com.deepstudent.app.runtime.agent.MainScopedChatTool
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.notes.api.MemoryNotes
import com.deepstudent.features.notes.api.WriteMemory
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun memoryStringProperty(maxLength: Int, minLength: Int = 1) = JsonValue.obj(
    "type" to JsonValue.text("string"),
    "minLength" to JsonValue.integer(minLength.toLong()),
    "maxLength" to JsonValue.integer(maxLength.toLong()),
)

private fun memoryIntegerProperty(minimum: Long, maximum: Long) = JsonValue.obj(
    "type" to JsonValue.text("integer"),
    "minimum" to JsonValue.integer(minimum),
    "maximum" to JsonValue.integer(maximum),
)

private fun memoryTextSchema(fields: Map<String, IntRange>, required: Set<String>) = ToolSchema.closedObject(
    fields.mapValues { (_, range) ->
        JsonValue.obj(
            "type" to JsonValue.text("string"),
            "minLength" to JsonValue.integer(range.first.toLong()),
            "maxLength" to JsonValue.integer(range.last.toLong()),
        )
    },
    required,
) { input ->
    input.keys().all { key ->
        val range = fields[key] ?: return@all false
        val text = (input[key] as? JsonValue.Text)?.value ?: return@all false
        text.codePointCount(0, text.length) in range
    }
}

/** Captures memory tools into the existing per-turn scoped registry and Broker path. */
internal class MainMemoryTurnSource(private val upstream: MainChatTurnSource, private val memory: MemoryNotes) : MainChatTurnSource {
    override suspend fun capture(plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures {
        val base = upstream.capture(plan, slot)
        if (plan.history?.memoryEnabled == false) return base
        val tools = listOf(
            MainScopedChatTool(SEARCH, "memory.vfs", handler = { searchHandler() }),
            MainScopedChatTool(READ, "memory.vfs", handler = { readHandler() }),
            MainScopedChatTool(WRITE, "memory.vfs", handler = { writeHandler() }),
        )
        return MainChatTurnFeatures(base.projectInstructions, base.additionalReferences, base.scopedTools + tools)
    }

    private fun searchHandler() = ToolHandler { value ->
        withContext(Dispatchers.IO) {
            val input = value as JsonValue.Object
            val query = (input["query"] as JsonValue.Text).value
            val limit = (input["topK"] as? JsonValue.Number)?.asLongOrNull()?.toInt() ?: 5
            val results = memory.searchMemory(query, limit).map { hit ->
                JsonValue.obj(
                    "noteId" to JsonValue.text(hit.id),
                    "title" to JsonValue.text(hit.title),
                    "content" to JsonValue.text(hit.content),
                    "updatedAt" to JsonValue.text(hit.updatedAt),
                )
            }
            ToolHandlerResult.Success(JsonValue.obj("results" to JsonValue.array(results)))
        }
    }

    private fun readHandler() = ToolHandler { value ->
        withContext(Dispatchers.IO) {
            val noteId = ((value as JsonValue.Object)["noteId"] as JsonValue.Text).value
            val note = memory.readMemory(noteId) ?: return@withContext ToolHandlerResult.Failure("MEMORY_NOT_FOUND")
            ToolHandlerResult.Success(
                JsonValue.obj(
                    "noteId" to JsonValue.text(note.id),
                    "title" to JsonValue.text(note.title),
                    "content" to JsonValue.text(note.content),
                ),
            )
        }
    }

    private fun writeHandler() = ToolHandler { value ->
        withContext(Dispatchers.IO) {
            val input = value as JsonValue.Object
            val tags = (input["tags"] as? JsonValue.Array)?.values?.mapNotNull { (it as? JsonValue.Text)?.value }.orEmpty()
            val note = memory.writeMemory(
                WriteMemory(
                    idempotencyKey = (input["idempotencyKey"] as JsonValue.Text).value,
                    title = (input["title"] as JsonValue.Text).value,
                    content = (input["content"] as JsonValue.Text).value,
                    tags = tags,
                ),
            )
            ToolHandlerResult.Success(JsonValue.obj("noteId" to JsonValue.text(note.id), "title" to JsonValue.text(note.title)))
        }
    }

    companion object {
        private val SEARCH = ToolDescriptor(
            "builtin-memory_search",
            "memory",
            1,
            "Search personal memories in the memory folder",
            ToolSchema.closedObject(
                mapOf("query" to memoryStringProperty(512), "topK" to memoryIntegerProperty(1, 10)),
                setOf("query"),
            ) { input ->
                val query = (input["query"] as? JsonValue.Text)?.value ?: return@closedObject false
                val limit = (input["topK"] as? JsonValue.Number)?.asLongOrNull()
                query.isNotBlank() && query.codePointCount(0, query.length) <= 512 && (limit == null || limit in 1..10)
            },
            ToolPolicy("memory.search", setOf(ToolTarget.APP), ToolAccess.READ, ToolSensitivity.HIGH, ToolProvenance.LOCAL),
        )
        private val READ = ToolDescriptor(
            "builtin-memory_read",
            "memory",
            1,
            "Read one personal memory by note ID",
            memoryTextSchema(mapOf("noteId" to 1..128), setOf("noteId")),
            ToolPolicy("memory.read", setOf(ToolTarget.APP), ToolAccess.READ, ToolSensitivity.HIGH, ToolProvenance.LOCAL),
        )
        private val WRITE = ToolDescriptor(
            "builtin-memory_write",
            "memory",
            1,
            "Write a personal memory with an idempotency key",
            ToolSchema.closedObject(
                mapOf(
                    "idempotencyKey" to memoryStringProperty(200),
                    "title" to memoryStringProperty(500),
                    "content" to memoryStringProperty(12_000),
                    "tags" to
                        JsonValue.obj(
                            "type" to JsonValue.text("array"),
                            "items" to JsonValue.obj("type" to JsonValue.text("string")),
                            "maxItems" to JsonValue.integer(100),
                        ),
                ),
                setOf("idempotencyKey", "title", "content"),
            ) { input ->
                val key = (input["idempotencyKey"] as? JsonValue.Text)?.value ?: return@closedObject false
                val title = (input["title"] as? JsonValue.Text)?.value ?: return@closedObject false
                val content = (input["content"] as? JsonValue.Text)?.value ?: return@closedObject false
                val tags = input["tags"] as? JsonValue.Array
                key.isNotBlank() && title.isNotBlank() && content.isNotBlank() && content.codePointCount(0, content.length) <= 12_000 &&
                    (tags == null || (tags.values.size <= 100 && tags.values.all { it is JsonValue.Text }))
            },
            ToolPolicy("memory.write", setOf(ToolTarget.APP), ToolAccess.WRITE, ToolSensitivity.HIGH, ToolProvenance.LOCAL),
        )
    }
}
