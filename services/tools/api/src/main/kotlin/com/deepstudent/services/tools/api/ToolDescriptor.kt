package com.deepstudent.services.tools.api

import com.deepstudent.core.common.json.JsonValue
import java.util.Collections
import java.util.Objects

private const val MAX_TOKEN_LENGTH = 128

/** Pure contract for versioned tool descriptors. Nothing here grants authorization. */
enum class ToolTarget { APP, LINUX, SHIZUKU }

enum class ToolAccess { NONE, READ, WRITE }

enum class ToolSensitivity { LOW, MEDIUM, HIGH }

enum class ToolProvenance { LOCAL, EXTERNAL }

class ToolPolicy(
    val capability: String,
    targets: Set<ToolTarget>,
    val access: ToolAccess,
    val sensitivity: ToolSensitivity,
    val provenance: ToolProvenance,
) {
    val targets: Set<ToolTarget> = Collections.unmodifiableSet(LinkedHashSet(targets))

    init {
        requireToken("capability", capability)
        require(this.targets.isNotEmpty()) { "tool policy needs at least one target" }
    }

    override fun equals(other: Any?): Boolean = other is ToolPolicy &&
        other.capability == capability &&
        other.targets == targets &&
        other.access == access &&
        other.sensitivity == sensitivity &&
        other.provenance == provenance

    override fun hashCode(): Int = Objects.hash(capability, targets, access, sensitivity, provenance)

    override fun toString(): String = "ToolPolicy(capability=$capability, targets=$targets, access=$access, " +
        "sensitivity=$sensitivity, provenance=$provenance)"

    companion object {
        internal fun requireToken(field: String, value: String) {
            require(value.isNotBlank()) { "tool $field must not be blank" }
            require(value.length <= MAX_TOKEN_LENGTH) { "tool $field exceeds $MAX_TOKEN_LENGTH characters" }
        }
    }
}

/**
 * The declared input contract of one tool: a frozen schema document plus a pure
 * validator derived from the same source. Validation never reads side effects.
 */
class ToolSchema private constructor(val json: JsonValue.Object, private val rule: (JsonValue) -> Boolean) {
    fun accepts(value: JsonValue): Boolean = rule(value)

    companion object {
        fun unrestricted(): ToolSchema = ToolSchema(JsonValue.Object.EMPTY) { true }

        /** Lengths follow JSON Schema (Unicode code points); [acceptsText] may add pure field rules. */
        fun requiredTextObject(fields: Map<String, IntRange>, acceptsText: (String, String) -> Boolean = { _, _ -> true }): ToolSchema {
            val lengths = fields.toMap()
            require(lengths.isNotEmpty()) { "text object must have required properties" }
            val properties = lengths.mapValues { (name, length) ->
                ToolPolicy.requireToken("schema property", name)
                require(length.first >= 0 && !length.isEmpty()) { "invalid text length range" }
                JsonValue.obj(
                    "type" to JsonValue.text("string"),
                    "minLength" to JsonValue.integer(length.first.toLong()),
                    "maxLength" to JsonValue.integer(length.last.toLong()),
                )
            }
            val json = JsonValue.obj(
                "type" to JsonValue.text("object"),
                "properties" to JsonValue.Object.from(properties),
                "required" to JsonValue.array(lengths.keys.map(JsonValue::text)),
                "additionalProperties" to JsonValue.bool(false),
            )
            return ToolSchema(json) { value ->
                val objectValue = value as? JsonValue.Object ?: return@ToolSchema false
                objectValue.size == lengths.size && lengths.all { (name, length) ->
                    val text = (objectValue[name] as? JsonValue.Text)?.value ?: return@all false
                    text.codePointCount(0, text.length) in length && acceptsText(name, text)
                }
            }
        }

        fun closedObject(
            properties: Map<String, JsonValue.Object>,
            required: Set<String>,
            validate: (JsonValue.Object) -> Boolean,
        ): ToolSchema {
            val fields = JsonValue.Object.from(properties)
            val mandatory = required.toSet()
            require(mandatory.all(fields::containsKey)) { "required properties must be declared" }
            fields.keys().forEach { ToolPolicy.requireToken("schema property", it) }
            val json = JsonValue.obj(
                "type" to JsonValue.text("object"),
                "properties" to fields,
                "required" to JsonValue.array(mandatory.map(JsonValue::text)),
                "additionalProperties" to JsonValue.bool(false),
            )
            return ToolSchema(json) { value ->
                value is JsonValue.Object && value.keys().all(fields::containsKey) && mandatory.all(value::containsKey) && validate(value)
            }
        }

        fun signedIntegerPair(first: String, second: String): ToolSchema {
            require(first.isNotBlank() && second.isNotBlank() && first != second) {
                "signedIntegerPair needs two distinct property names"
            }
            ToolPolicy.requireToken("schema property", first)
            ToolPolicy.requireToken("schema property", second)
            val json = JsonValue.obj(
                "type" to JsonValue.text("object"),
                "properties" to JsonValue.obj(
                    first to integerProperty(),
                    second to integerProperty(),
                ),
                "required" to JsonValue.array(listOf(JsonValue.text(first), JsonValue.text(second))),
                "additionalProperties" to JsonValue.bool(true),
            )
            return ToolSchema(json) { value ->
                val objectValue = value as? JsonValue.Object ?: return@ToolSchema false
                val left = objectValue[first] as? JsonValue.Number ?: return@ToolSchema false
                val right = objectValue[second] as? JsonValue.Number ?: return@ToolSchema false
                left.asLongOrNull() != null && right.asLongOrNull() != null
            }
        }

        private fun integerProperty(): JsonValue.Object = JsonValue.obj(
            "type" to JsonValue.text("integer"),
            "minimum" to JsonValue.Number.raw(Long.MIN_VALUE.toString()),
            "maximum" to JsonValue.Number.raw(Long.MAX_VALUE.toString()),
        )
    }
}

class ToolDescriptor(
    val name: String,
    val owner: String,
    val version: Int,
    val description: String,
    val input: ToolSchema,
    val policy: ToolPolicy,
) {
    init {
        require(NAME_PATTERN.matches(name)) { "tool name $name is not a valid provider name" }
        require(version > 0) { "tool version must be positive" }
        ToolPolicy.requireToken("owner", owner)
        require(description.length <= MAX_DESCRIPTION_LENGTH) {
            "tool description exceeds $MAX_DESCRIPTION_LENGTH characters"
        }
    }

    override fun equals(other: Any?): Boolean = other is ToolDescriptor &&
        other.name == name &&
        other.owner == owner &&
        other.version == version &&
        other.description == description &&
        other.input.json == input.json &&
        other.policy == policy

    override fun hashCode(): Int = Objects.hash(name, owner, version, description, input.json, policy)

    override fun toString(): String = "ToolDescriptor(name=$name, owner=$owner, version=$version)"

    companion object {
        const val MAX_DESCRIPTION_LENGTH: Int = 1024
        val NAME_PATTERN: Regex = Regex("[A-Za-z0-9_-]{1,128}")
    }
}

/** Only JSON output or a stable error code; never an exception across the boundary. */
sealed interface ToolHandlerResult {
    data class Success(val output: JsonValue) : ToolHandlerResult

    data class Failure(val code: String) : ToolHandlerResult {
        init {
            ToolPolicy.requireToken("error code", code)
        }
    }
}

fun interface ToolHandler {
    suspend fun handle(arguments: JsonValue): ToolHandlerResult
}

/** Descriptions only: a catalog never exposes handlers or authorization. */
interface ToolCatalog {
    fun lookup(name: String): ToolDescriptor?

    fun snapshot(): List<ToolDescriptor>
}
