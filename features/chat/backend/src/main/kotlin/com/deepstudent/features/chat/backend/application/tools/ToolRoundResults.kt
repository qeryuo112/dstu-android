package com.deepstudent.features.chat.backend.application.tools

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.tools.api.PreparedToolCall
import com.deepstudent.services.tools.api.ToolAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One slot's outcome, always kept in declaration order by the scheduler. */
internal sealed interface ToolCallOutcome {
    data class Success(val output: JsonValue) : ToolCallOutcome

    data class Failure(val code: String) : ToolCallOutcome
}

/**
 * One scheduled slot: either an executable prepared call with trusted access information, or a
 * synthesized stable failure that stays in its original position and never reaches the dispatcher.
 */
internal sealed interface ToolSlot {
    val access: ToolRoundAccess
    val resourceKey: String?

    class Failure(val code: String) : ToolSlot {
        override val access: ToolRoundAccess = ToolRoundAccess.SERIAL_READ
        override val resourceKey: String? = null
    }

    class Executable(val call: PreparedToolCall, override val access: ToolRoundAccess) : ToolSlot {
        override val resourceKey: String? get() = call.resourceKey
    }

    companion object {
        fun ready(call: PreparedToolCall): ToolSlot = when {
            call.access == ToolAccess.WRITE && call.resourceKey == null -> Failure(ToolRoundResults.RESOURCE_REQUIRED)
            call.access == ToolAccess.WRITE -> Executable(call, ToolRoundAccess.SERIAL_WRITE)
            call.access == ToolAccess.READ && call.parallelSafe -> Executable(call, ToolRoundAccess.PARALLEL_READ)
            else -> Executable(call, ToolRoundAccess.SERIAL_READ)
        }
    }
}

/** One bounded result for both durable publication and the live provider continuation. */
class ToolRoundResult internal constructor(
    val declaration: ModelToolDeclaration,
    val payload: JsonValue,
    val error: String?,
    internal val wireText: String,
) {
    override fun toString(): String = "ToolRoundResult(redacted)"
}

/**
 * Packs one executed batch back into provider history: one assistant tool-call message in
 * declaration order followed by one tool result per call. Large canonical results are stored once
 * and replaced by a bounded reference; a storage failure stays in its own slot as a stable error.
 */
internal object ToolRoundResults {
    const val ARGUMENTS_INVALID = "ARGUMENTS_INVALID"
    const val TOOL_NOT_ADVERTISED = "TOOL_NOT_ADVERTISED"
    const val RESOURCE_REQUIRED = "RESOURCE_REQUIRED"
    const val EXECUTION_FAILED = "EXECUTION_FAILED"
    const val OUTPUT_TOO_LARGE = "OUTPUT_TOO_LARGE"
    const val ARTIFACT_STORE_FAILED = "ARTIFACT_STORE_FAILED"

    const val BOUND_BYTES = 2048
    const val ABSOLUTE_BYTES = 1_048_576

    private val MACHINE_CODE = Regex("[A-Z][A-Z0-9_]{0,63}")

    fun sanitizeCode(code: String): String = if (MACHINE_CODE.matches(code)) code else EXECUTION_FAILED

    fun assistantToolCalls(calls: List<ModelToolDeclaration>): String = JsonValue.array(
        calls.map { declaration ->
            JsonValue.obj(
                "id" to JsonValue.text(declaration.callId),
                "type" to JsonValue.text("function"),
                "function" to JsonValue.obj(
                    "name" to JsonValue.text(declaration.name),
                    "arguments" to JsonValue.text(declaration.arguments?.literal() ?: "{}"),
                ),
            )
        },
    ).literal()

    suspend fun materialize(declaration: ModelToolDeclaration, outcome: ToolCallOutcome, artifacts: ToolArtifactSink): ToolRoundResult {
        currentCoroutineContext().ensureActive()
        return when (outcome) {
            is ToolCallOutcome.Failure -> failed(declaration, outcome.code)
            is ToolCallOutcome.Success -> success(declaration, outcome.output, artifacts)
        }
    }

    private suspend fun success(declaration: ModelToolDeclaration, output: JsonValue, artifacts: ToolArtifactSink): ToolRoundResult {
        val canonical = output.canonical()
        val bytes = canonical.toByteArray(Charsets.UTF_8)
        return when {
            bytes.size > ABSOLUTE_BYTES -> failed(declaration, OUTPUT_TOO_LARGE)

            bytes.size > BOUND_BYTES && declaration.name !in com.deepstudent.features.chat.backend.goal.LOCAL_GOAL_TOOLS ->
                bounded(declaration, canonical, bytes, artifacts)

            else -> ToolRoundResult(declaration, output, null, canonical)
        }
    }

    private suspend fun bounded(
        declaration: ModelToolDeclaration,
        canonical: String,
        bytes: ByteArray,
        artifacts: ToolArtifactSink,
    ): ToolRoundResult {
        currentCoroutineContext().ensureActive()
        val reference = try {
            artifacts.store(bytes.copyOf())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (reference == null || !validReference(reference, bytes)) return failed(declaration, ARTIFACT_STORE_FAILED)
        val payload = referenceJson(canonical, bytes, reference)
        return ToolRoundResult(declaration, payload, null, payload.literal())
    }

    private fun validReference(reference: ToolArtifactRef, bytes: ByteArray): Boolean = reference.bytes == bytes.size.toLong() &&
        reference.sha256 == Digests.sha256Hex(bytes) &&
        reference.attachmentId.isNotEmpty() &&
        reference.resourceId.isNotEmpty()

    private fun referenceJson(canonical: String, bytes: ByteArray, reference: ToolArtifactRef): JsonValue.Object = JsonValue.obj(
        "truncated" to JsonValue.bool(true),
        "attachment_id" to JsonValue.text(reference.attachmentId),
        "resource_id" to JsonValue.text(reference.resourceId),
        "sha256" to JsonValue.text(reference.sha256),
        "bytes" to JsonValue.integer(bytes.size.toLong()),
        "preview" to JsonValue.text(toolResultPreview(canonical, BOUND_BYTES)),
    )

    private fun failed(declaration: ModelToolDeclaration, code: String): ToolRoundResult {
        val error = sanitizeCode(code)
        val payload = JsonValue.obj("error" to JsonValue.text(error))
        return ToolRoundResult(declaration, payload, error, payload.canonical())
    }
}
