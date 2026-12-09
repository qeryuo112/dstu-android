package com.deepstudent.services.tools.api

import com.deepstudent.core.common.json.JsonValue

/** Where a tool call originates. The host injects it; model output cannot choose it. */
enum class ToolOrigin { CHAT, SCRIPT, PLUGIN }

/** The trusted caller identity behind a turn. [principal] is a host-provided opaque token. */
data class ToolCaller(val origin: ToolOrigin, val principal: String)

/** One model-supplied tool call. Shape is validated by the dispatcher, not here. */
data class ToolInvocation(val callId: String, val name: String, val arguments: JsonValue)

/** Stable refusal/result codes. Bounded, uppercase and payload-free. */
object ToolDispatchCodes {
    const val TOOL_NOT_FOUND = "TOOL_NOT_FOUND"
    const val CALL_ID_INVALID = "CALL_ID_INVALID"
    const val PRINCIPAL_INVALID = "PRINCIPAL_INVALID"
    const val TOOL_NAME_INVALID = "TOOL_NAME_INVALID"
    const val ARGUMENTS_INVALID = "ARGUMENTS_INVALID"
    const val ARGUMENTS_TOO_LARGE = "ARGUMENTS_TOO_LARGE"
    const val ARGUMENTS_TOO_DEEP = "ARGUMENTS_TOO_DEEP"
    const val ARGUMENTS_TOO_COMPLEX = "ARGUMENTS_TOO_COMPLEX"
    const val TARGET_UNAVAILABLE = "TARGET_UNAVAILABLE"
    const val TARGET_NOT_ALLOWED = "TARGET_NOT_ALLOWED"
    const val RESOURCE_REQUIRED = "RESOURCE_REQUIRED"
    const val DUPLICATE_CALL = "DUPLICATE_CALL"
    const val TURN_LIMIT = "TURN_LIMIT"
    const val PREPARED_INVALID = "PREPARED_INVALID"
    const val PREPARED_REUSED = "PREPARED_REUSED"
    const val STALE_ENTRY = "STALE_ENTRY"
    const val BINDING_CHANGED = "BINDING_CHANGED"
    const val EXECUTION_FAILED = "EXECUTION_FAILED"
    const val OUTPUT_TOO_LARGE = "OUTPUT_TOO_LARGE"
}

/**
 * Machine binding computed by the trusted [ToolBindingResolver]. `target` and `uid` are never taken
 * from model input. `durationMillis` bounds the authorized execution window; the user confirmation
 * wait is bounded separately by the approval broker's confirmation budget. `outputBytes` bounds the
 * result.
 */
data class ToolBinding(val target: ToolTarget, val uid: Int, val resourceKey: String?, val durationMillis: Long, val outputBytes: Int) {
    init {
        require(uid >= 0) { "tool binding uid must not be negative" }
        require(durationMillis in 1..MAX_DURATION_MILLIS) { "tool binding duration is out of range" }
        require(outputBytes in 0..MAX_OUTPUT_BYTES) { "tool binding output budget is out of range" }
        resourceKey?.let { require(RESOURCE_KEY_PATTERN.matches(it)) { "tool binding resource key is invalid" } }
    }

    companion object {
        const val MAX_DURATION_MILLIS: Long = 300_000
        const val MAX_OUTPUT_BYTES: Int = 1_048_576
        private val RESOURCE_KEY_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
    }
}

/** Trusted host policy: maps a caller/descriptor/arguments triple to machine values, or refuses. */
fun interface ToolBindingResolver {
    fun resolve(caller: ToolCaller, descriptor: ToolDescriptor, arguments: JsonValue): ToolBinding?
}

/**
 * Per-turn dispatcher state: sticky external provenance and a bounded set of accepted call IDs in
 * the same scope. Only host Kotlin constructs it; model JSON cannot reach this class.
 */
class ToolTurnState {
    private val lock = Any()
    private val accepted = LinkedHashSet<String>()
    private var external = false

    fun isExternal(): Boolean = synchronized(lock) { external }

    fun hasAccepted(scopeKey: String): Boolean = synchronized(lock) { scopeKey in accepted }

    /** Reserves a call scope once. A duplicate or an exhausted budget returns false. */
    fun acceptOnce(scopeKey: String): Boolean = synchronized(lock) {
        when {
            scopeKey in accepted -> false

            accepted.size >= MAX_ACCEPTED -> false

            else -> {
                accepted.add(scopeKey)
                true
            }
        }
    }

    /** Sticky: a real external reply keeps the turn external even after an oversized result. */
    fun markExternal() = synchronized(lock) { external = true }

    companion object {
        const val MAX_ACCEPTED = 200
    }
}

/** Trusted per-turn context. The gate owns the actual approval; the dispatcher owns dispatch. */
class ToolSession(val caller: ToolCaller, val gate: ToolExecutionGate, val turn: ToolTurnState)

/** What the gate (and its audit) sees. Never contains a handler or a capability grant. */
data class ToolApproval(
    val caller: ToolCaller,
    val descriptor: ToolDescriptor,
    val binding: ToolBinding,
    val fingerprint: String,
    val externalReapproval: Boolean,
    /** Live approval UI only; not part of the machine binding or audit. */
    val reviewText: String? = null,
) {
    init {
        require(fingerprint.isNotBlank()) { "tool approval fingerprint must not be blank" }
    }

    override fun toString(): String = "ToolApproval(redacted)"
}

/**
 * Suspend authorization bridge. The App implements it over the real capability broker; the
 * dispatcher never approves on its own and never exposes an always-allow adapter.
 */
interface ToolExecutionGate {
    val parallelSafe: Boolean get() = false

    suspend fun authorize(approval: ToolApproval, run: suspend () -> ToolDispatchResult): ToolDispatchResult
}

/**
 * An opaque, single-consume prepared call. It exposes only scheduling read information; there is no
 * handler reference and no way to execute it besides [ToolDispatchPort.execute].
 */
interface PreparedToolCall {
    val descriptor: ToolDescriptor
    val resourceKey: String?
    val access: ToolAccess
    val parallelSafe: Boolean
}

sealed interface ToolPreparation {
    data class Rejected(val code: String) : ToolPreparation

    data class Ready(val call: PreparedToolCall) : ToolPreparation
}

sealed interface ToolDispatchResult {
    data class Success(val output: JsonValue, val external: Boolean) : ToolDispatchResult

    data class Failure(val code: String) : ToolDispatchResult {
        init {
            require(code.isNotBlank() && code.length <= 64) { "tool dispatch failure code is invalid" }
        }
    }
}

/** Minimal port the scheduler depends on: prepare once, then execute exactly once. */
interface ToolDispatchPort {
    fun prepare(session: ToolSession, invocation: ToolInvocation): ToolPreparation

    suspend fun execute(prepared: PreparedToolCall): ToolDispatchResult
}
