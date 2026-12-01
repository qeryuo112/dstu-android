package com.deepstudent.features.chat.backend.application

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatVariant

class ChatSkillProjection(val state: JsonValue.Object, val active: JsonValue.Array?, val loaded: JsonValue.Array?)

object ChatSessionSkillProjection {
    fun branch(saved: JsonValue.Object?, active: JsonValue.Array?, loaded: JsonValue.Array?): ChatSkillProjection {
        val state = saved ?: JsonValue.Object.Builder().putIfNotNull(MANUAL, active).putIfNotNull(AGENTIC, loaded).build()
        return project(state, increment = state.readIds(BRANCH_LOCAL).isNotEmpty())
    }

    fun activate(variant: ChatVariant): ChatSkillProjection? {
        val meta = variant.metadata as? JsonValue.Object ?: return null
        val snapshot =
            (meta["skillSnapshotAfter"] as? JsonValue.Object) ?: (meta["skillSnapshotBefore"] as? JsonValue.Object) ?: return null
        return project(snapshot, increment = true, normalizeAgentic = true)
    }

    private fun project(state: JsonValue.Object, increment: Boolean, normalizeAgentic: Boolean = false): ChatSkillProjection {
        val manual = state.readIds(MANUAL)
        val agentic = state.readIds(AGENTIC)
        val required = state.readIds(MODE_REQUIRED)
        val version = (state["version"] as? JsonValue.Number)?.literal?.toULongOrNull() ?: 0uL
        val updated = (state.asMap() - BRANCH_LOCAL).toMutableMap()
        if (normalizeAgentic) {
            val stable = agentic.wireIds()
            if (stable == null) updated.remove(AGENTIC) else updated[AGENTIC] = stable
        }
        val next = if (increment && version < ULong.MAX_VALUE) version + 1uL else version
        updated["version"] = JsonValue.Number.raw(next.toString())
        updated["legacyMigrated"] = JsonValue.Bool(false)
        return ChatSkillProjection(JsonValue.Object.from(updated), manual.wireIds(), (agentic + required).wireIds())
    }

    private fun JsonValue.Object.readIds(key: String): List<String> = (this[key] as? JsonValue.Array)?.values.orEmpty()
        .filterIsInstance<JsonValue.Text>().map(JsonValue.Text::value)

    private fun List<String>.wireIds(): JsonValue.Array? = distinct().sortedWith { a, b ->
        val left = a.encodeToByteArray()
        val right = b.encodeToByteArray()
        compareUtf8(left, right)
    }.takeIf { it.isNotEmpty() }?.map(JsonValue::text)?.let(JsonValue::array)

    private fun compareUtf8(a: ByteArray, b: ByteArray): Int {
        for (index in 0 until minOf(a.size, b.size)) {
            val order = (a[index].toInt() and 255).compareTo(b[index].toInt() and 255)
            if (order != 0) return order
        }
        return a.size.compareTo(b.size)
    }

    private const val MANUAL = "manualPinnedSkillIds"
    private const val AGENTIC = "agenticSessionSkillIds"
    private const val MODE_REQUIRED = "modeRequiredBundleIds"
    private const val BRANCH_LOCAL = "branchLocalSkillIds"
}
