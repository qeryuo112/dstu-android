package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.script.api.ScriptLimits
import java.time.Duration

/** App-private runtime payload; the tool JSON is confined to [arguments]. */
internal data class MainPtcChildSubmission(val parent: Parent, val arguments: JsonValue.Object, val limits: ScriptLimits) {
    fun encode(): JsonValue.Object = JsonValue.obj(
        "parent" to parent.encode(),
        "arguments" to arguments,
        "limits" to encodeLimits(limits),
    )

    data class Parent(val task: RuntimeTaskGeneration, val ownerId: String, val ownerEpoch: Long) {
        init {
            require(ownerId.isNotBlank() && ownerEpoch > 0) { "invalid PTC parent ownership" }
        }

        fun encode(): JsonValue.Object = JsonValue.Object.Builder()
            .put("taskId", task.taskId.value)
            .put("generation", task.generation)
            .put("ownerId", ownerId)
            .put("ownerEpoch", ownerEpoch)
            .build()

        companion object {
            fun capture(snapshot: RuntimeSnapshot): Parent = Parent(
                RuntimeTaskGeneration(snapshot.taskId, snapshot.ownership.generation),
                checkNotNull(snapshot.ownership.ownerId) { "PTC_PARENT_STALE" },
                snapshot.ownership.ownerEpoch,
            )
        }
    }

    companion object {
        fun decode(payload: JsonValue): MainPtcChildSubmission {
            require(payload is JsonValue.Object) { "invalid PTC payload" }
            val decoded = MainPtcChildSubmission(
                decodeParent(payload.objectField("parent")),
                payload.objectField("arguments"),
                decodeLimits(payload.objectField("limits")),
            )
            require(decoded.encode() == payload) { "invalid PTC payload fields" }
            return decoded
        }

        private fun decodeParent(value: JsonValue.Object): Parent = Parent(
            RuntimeTaskGeneration(TaskId.parse(value.text("taskId")), value.long("generation")),
            value.text("ownerId"),
            value.long("ownerEpoch"),
        )

        private fun encodeLimits(limits: ScriptLimits): JsonValue.Object = JsonValue.Object.Builder()
            .put("sourceBytes", limits.maxSourceBytes)
            .put("toolCalls", limits.maxToolCalls)
            .put("wallNanos", limits.wallTime.toNanos())
            .put("memoryBytes", limits.maxMemoryBytes)
            .put("stackBytes", limits.maxStackBytes)
            .put("engineTicks", limits.maxEngineTicks)
            .put("resultBytes", limits.maxResultBytes)
            .build()

        private fun decodeLimits(value: JsonValue.Object): ScriptLimits = ScriptLimits(
            maxSourceBytes = Math.toIntExact(value.long("sourceBytes")),
            maxToolCalls = Math.toIntExact(value.long("toolCalls")),
            wallTime = Duration.ofNanos(value.long("wallNanos")),
            maxMemoryBytes = value.long("memoryBytes"),
            maxStackBytes = value.long("stackBytes"),
            maxEngineTicks = Math.toIntExact(value.long("engineTicks")),
            maxResultBytes = Math.toIntExact(value.long("resultBytes")),
        )

        private fun JsonValue.Object.objectField(key: String): JsonValue.Object =
            requireNotNull(get(key) as? JsonValue.Object) { "invalid PTC object field" }

        private fun JsonValue.Object.text(key: String): String = requireNotNull((get(key) as? JsonValue.Text)?.value) {
            "invalid PTC text field"
        }

        private fun JsonValue.Object.long(key: String): Long =
            requireNotNull((get(key) as? JsonValue.Number)?.asLongOrNull()) { "invalid PTC number field" }
    }
}
