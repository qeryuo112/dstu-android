package com.deepstudent.features.chat.backend.attachment

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.services.providers.api.ProviderProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.net.URI

/**
 * DeepSeek official Flash Responses document upload candidate
 * (frozen `chat-pipeline/src/deepseek-documents.ts` +
 * `llm/src/deepseek_files.ts`).
 *
 * Scope contract, stated explicitly:
 * - Only the official Responses endpoint (origin `https://api.deepseek.com`,
 *   model `deepseek-flash`, protocol Responses) plus the explicit
 *   `deepseek.chat.files` opt-in enable document upload; every other route
 *   returns [DeepSeekFilesGate.Gate.Unavailable] instead of guessing.
 * - The setting key and enable semantics mirror the frozen
 *   `ctx.settings.get('deepseek.chat.files') !== 'true'` early return; the
 *   candidate receives the flag as a value, it never reads settings itself.
 * - Purpose/name extension rules live in
 *   [ChatAttachmentBudgets.deepseekDocumentPurpose]; purpose budgets are
 *   enforced by the bounded reader, never by truncation.
 * - At most [ChatAttachmentBudgets.MAX_FILES_PER_REQUEST] files per request.
 * - Uploaded provider ids are reused only inside the same [ReuseKey] binding
 *   (config id + resource sha256); a different binding uploads again.
 * - File names come from verified `AttachmentMetadata.name` only; CR/LF and
 *   control characters are rejected before they can enter a multipart header.
 * - The upload itself goes through an injected [DeepSeekFilesTransport]; the
 *   candidate never opens a network connection on its own. Real transports
 *   belong to the owner lane; tests use loopback or fake transports.
 * - Cancellation spans the whole loop: the [DeepSeekUploadTarget.cancel] hook
 *   runs between every file, so CancellationException propagates and no fake
 *   receipt is produced after a cancelled call.
 * - Results carry the returned `file-api-` durable id; responses that do not
 *   match that shape are fixed failures.
 * - Diagnostics carry owner/stage/outcome only; never bytes, names, keys.
 */
object DeepSeekFilesGate {
    const val OFFICIAL_ORIGIN = "https://api.deepseek.com"
    const val OFFICIAL_MODEL = "deepseek-flash"

    /** Frozen settings key for the explicit opt-in. */
    const val SETTINGS_KEY = "deepseek.chat.files"

    /** Frozen `isOfficialDeepseekFlashResponses` + the explicit files opt-in. */
    fun enabled(baseUrl: String, model: String, protocol: ProviderProtocol, filesEnabled: Boolean): Boolean =
        filesEnabled && officialResponses(baseUrl, model, protocol)

    /** Frozen `isOfficialDeepseekFlashResponses`: exact origin + model + protocol. */
    fun officialResponses(baseUrl: String, model: String, protocol: ProviderProtocol): Boolean {
        if (protocol != ProviderProtocol.OPENAI_RESPONSES || model != OFFICIAL_MODEL) return false
        val url = runCatching { URI(baseUrl) }.getOrNull() ?: return false
        return url.scheme.equals("https", ignoreCase = true) && url.host.equals("api.deepseek.com", ignoreCase = true) &&
            url.port in setOf(-1, 443) && url.rawUserInfo == null
    }

    sealed interface Gate {
        data class Allowed(val purpose: String, val maxBytes: Long) : Gate

        data object Unavailable : Gate

        data class Rejected(val code: String, val message: String) : Gate
    }

    fun gate(target: DeepSeekUploadTarget, fileName: String): Gate {
        if (!enabled(target.baseUrl, target.model, target.protocol, target.filesEnabled)) return Gate.Unavailable
        if (fileName.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            return Gate.Rejected(CODE_UNSUPPORTED_NAME, "deepseek file name has control characters")
        }
        val purpose = ChatAttachmentBudgets.deepseekDocumentPurpose(fileName)
            ?: return Gate.Rejected(CODE_UNSUPPORTED_NAME, "deepseek purpose unavailable for this file type")
        val maxBytes = ChatAttachmentBudgets.purposeMaxBytes(purpose)
            ?: return Gate.Rejected(CODE_UNSUPPORTED_NAME, "deepseek purpose unavailable for this file type")
        return Gate.Allowed(purpose, maxBytes)
    }

    const val CODE_UNSUPPORTED_NAME = "DEEPSEEK_FILE_NAME_UNSUPPORTED"
    const val CODE_TOO_MANY = "DEEPSEEK_FILE_COUNT_EXCEEDED"
    const val CODE_UPLOAD_FAILED = "DEEPSEEK_FILE_UPLOAD_FAILED"
    const val CODE_BAD_RESPONSE = "DEEPSEEK_FILE_BAD_RESPONSE"
}

/**
 * Resolved upload target: frozen route tuple plus the explicit opt-in and
 * config binding. Grouped so the planner takes one object instead of a
 * positional list.
 */
data class DeepSeekUploadTarget(
    val baseUrl: String,
    val model: String,
    val protocol: ProviderProtocol,
    val configId: String,
    val filesEnabled: Boolean,
)

/**
 * Reuse binding for provider file ids: an uploaded id may only be reused when
 * the provider config and the resource content hash both match, mirroring the
 * frozen `deepseek_config_id` + file identity checks.
 */
data class ReuseKey(val configId: String, val sha256: String) {
    init {
        require(configId.isNotBlank() && configId.length <= 128) { "invalid reuse config id" }
        require(Regex("[0-9a-f]{64}").matches(sha256)) { "invalid reuse sha256" }
    }
}

/** One transport request; bytes are the bounded-read snapshot already verified. */
class DeepSeekFileUpload(val durableId: String, val fileName: String, val purpose: String, bytes: ByteArray) {
    val bytes: ByteArray = bytes.copyOf()
    val size: Long get() = bytes.size.toLong()

    override fun toString(): String = "DeepSeekFileUpload(durableId=$durableId, purpose=$purpose, size=$size)"
}

sealed interface DeepSeekUploadOutcome {
    data class Uploaded(val durableId: String, val providerFileId: String) : DeepSeekUploadOutcome

    data class Skipped(val durableId: String, val code: String) : DeepSeekUploadOutcome

    data class Failed(val code: String, val message: String) : DeepSeekUploadOutcome
}

/**
 * Pluggable transport boundary. The candidate never opens sockets; the owner
 * lane binds a real transport, tests bind a loopback or fake one.
 */
fun interface DeepSeekFilesTransport {
    /**
     * Returns the provider file id (`file-api-` prefix) or throws
     * [DeepSeekFilesTransportException] with a fixed code.
     */
    suspend fun upload(request: DeepSeekFileUpload, endpoint: String, body: MultipartBody): String
}

class DeepSeekFilesTransportException(val code: String, message: String) : Exception(message)

/** Multipart body bytes plus the exact Content-Type header to send. */
class MultipartBody(val bytes: ByteArray, val contentType: String)

/**
 * Builds the `multipart/form-data` body exactly like the frozen
 * `uploadDeepseekDocument` (purpose + optional expires_after + file part) so
 * a loopback transport can assert the bytes in tests. The file name is
 * header-escaped and pre-validated for CR/LF.
 */
object DeepSeekFilesBody {
    fun build(upload: DeepSeekFileUpload, expiresAfterSeconds: Long? = null): MultipartBody {
        if (upload.fileName.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            throw DeepSeekFilesTransportException(DeepSeekFilesGate.CODE_UNSUPPORTED_NAME, "file name has control characters")
        }
        val boundary = "----dstu${java.util.UUID.randomUUID().toString().replace("-", "")}"
        val out = java.io.ByteArrayOutputStream()
        val writer = PartWriter(out, boundary)
        writer.field("purpose", upload.purpose)
        if (expiresAfterSeconds != null) {
            writer.field("expires_after[anchor]", "created_at")
            writer.field("expires_after[seconds]", expiresAfterSeconds.toString())
        }
        writer.fileField("file", escapeHeader(upload.fileName), upload.bytes)
        writer.finalBoundary()
        return MultipartBody(out.toByteArray(), "multipart/form-data; boundary=$boundary")
    }

    private class PartWriter(private val out: java.io.ByteArrayOutputStream, private val boundary: String) {
        fun open() {
            line("--$boundary")
        }

        fun line(text: String) {
            out.write(text.toByteArray(Charsets.UTF_8))
            out.write("\r\n".toByteArray(Charsets.UTF_8))
        }

        fun field(name: String, value: String) {
            open()
            line("Content-Disposition: form-data; name=\"$name\"")
            line("")
            line(value)
        }

        fun fileField(name: String, fileName: String, bytes: ByteArray) {
            open()
            line("Content-Disposition: form-data; name=\"$name\"; filename=\"$fileName\"")
            line("Content-Type: application/octet-stream")
            line("")
            out.write(bytes)
            out.write("\r\n".toByteArray(Charsets.UTF_8))
        }

        fun finalBoundary() {
            line("--$boundary--")
        }
    }

    private fun escapeHeader(name: String): String = name.replace("\\", "\\\\").replace("\"", "\\\"")
}

/**
 * Turn-level upload planner. Reads go through [BoundedAttachmentReader] with
 * the purpose budget; uploads through the injected transport with
 * cancellation between every file, exactly like the frozen loop.
 */
class DeepSeekDocumentUploader(
    private val reader: BoundedAttachmentReader,
    private val transport: DeepSeekFilesTransport,
    private val logger: Logger = NoopLogger,
) {
    data class Plan(
        val target: DeepSeekUploadTarget,
        val refs: List<ChatAttachmentRef>,
        val reuse: Map<ReuseKey, String> = emptyMap(),
        val expiresAfterSeconds: Long? = null,
        val cancel: () -> Unit = {},
    ) {
        override fun toString(): String = "DocumentUploadPlan(files=${refs.size})"
    }

    suspend fun uploadAll(plan: Plan): UploadBatch {
        val started = System.nanoTime()
        return try {
            runPlan(plan.copy(refs = plan.refs.toList(), reuse = plan.reuse.toMap())).also {
                log(if (it is UploadBatch.Completed) "completed" else "rejected", started, plan.refs.size)
            }
        } catch (failure: CancellationException) {
            log("cancelled", started, plan.refs.size)
            throw failure
        } catch (_: DeepSeekFilesTransportException) {
            log("failed", started, plan.refs.size)
            unavailable()
        }
    }

    private suspend fun runPlan(plan: Plan): UploadBatch {
        if (plan.refs.size > ChatAttachmentBudgets.MAX_FILES_PER_REQUEST) {
            return UploadBatch.Failed(DeepSeekFilesGate.CODE_TOO_MANY, "deepseek file count exceeded")
        }
        val target = plan.target
        if (!DeepSeekFilesGate.enabled(target.baseUrl, target.model, target.protocol, target.filesEnabled)) return unavailable()
        val uploaded = LinkedHashMap<String, String>()
        val skipped = mutableListOf<DeepSeekUploadOutcome.Skipped>()
        for (ref in plan.refs) {
            currentCoroutineContext().ensureActive()
            plan.cancel()
            when (val result = uploadRef(plan, ref)) {
                is DeepSeekUploadOutcome.Uploaded -> uploaded[result.durableId] = result.providerFileId
                is DeepSeekUploadOutcome.Skipped -> skipped += result
                is DeepSeekUploadOutcome.Failed -> return UploadBatch.Failed(result.code, result.message)
            }
        }
        return UploadBatch.Completed(uploaded.toMap(), skipped.toList())
    }

    private suspend fun uploadRef(plan: Plan, ref: ChatAttachmentRef): DeepSeekUploadOutcome =
        when (val gate = DeepSeekFilesGate.gate(plan.target, ref.fileName)) {
            is DeepSeekFilesGate.Gate.Unavailable -> DeepSeekUploadOutcome.Failed(DeepSeekFilesGate.CODE_UPLOAD_FAILED, "route unavailable")
            is DeepSeekFilesGate.Gate.Rejected -> DeepSeekUploadOutcome.Skipped(ref.durableId, gate.code)
            is DeepSeekFilesGate.Gate.Allowed -> readAndUpload(plan, ref, gate)
        }

    private suspend fun readAndUpload(plan: Plan, ref: ChatAttachmentRef, gate: DeepSeekFilesGate.Gate.Allowed): DeepSeekUploadOutcome =
        when (val read = reader.readBounded(ref.durableId, gate.maxBytes, plan.cancel)) {
            is ChatAttachmentRead.Failed -> DeepSeekUploadOutcome.Failed(read.code, read.message)

            is ChatAttachmentRead.Loaded -> if (read.sha256 != ref.sha256 || read.metadata.name != ref.fileName) {
                DeepSeekUploadOutcome.Failed(BoundedAttachmentReader.CODE_HASH, "attachment reference changed")
            } else {
                sendVerified(plan, ref, gate.purpose, read)
            }
        }

    private suspend fun sendVerified(
        plan: Plan,
        ref: ChatAttachmentRef,
        purpose: String,
        read: ChatAttachmentRead.Loaded,
    ): DeepSeekUploadOutcome {
        val binding = ReuseKey(plan.target.configId, read.sha256)
        val providerId = plan.reuse[binding] ?: withTimeout(245_000) {
            val upload = DeepSeekFileUpload(ref.durableId, read.metadata.name, purpose, read.bytes)
            val body = DeepSeekFilesBody.build(upload, plan.expiresAfterSeconds)
            transport.upload(upload, OFFICIAL_FILES_ENDPOINT, body)
        }
        currentCoroutineContext().ensureActive()
        plan.cancel()
        if (!FILE_ID.matches(providerId)) {
            return DeepSeekUploadOutcome.Failed(DeepSeekFilesGate.CODE_BAD_RESPONSE, "deepseek files did not return a file id")
        }
        return DeepSeekUploadOutcome.Uploaded(ref.durableId, providerId)
    }

    private fun unavailable() = UploadBatch.Failed(DeepSeekFilesGate.CODE_UPLOAD_FAILED, "deepseek files route unavailable")

    private fun log(outcome: String, started: Long, files: Int) {
        val fields = JsonValue.Object.Builder().put("owner", "features/chat/backend/attachment")
            .put("stage", "attachment.upload").put("outcome", outcome).put("files", files)
            .put("duration_ms", (System.nanoTime() - started) / 1_000_000).build()
        runCatching { logger.log(LogRecord(LogLevel.INFO, "attachment.upload", fields = fields)) }
    }

    sealed interface UploadBatch {
        data class Completed(val providerFileIds: Map<String, String>, val skipped: List<DeepSeekUploadOutcome.Skipped>) : UploadBatch

        data class Failed(val code: String, val message: String) : UploadBatch
    }

    companion object {
        const val OFFICIAL_FILES_ENDPOINT = "https://api.deepseek.com/files"
        private val FILE_ID = Regex("file-api-[A-Za-z0-9_-]{1,250}")
    }
}

/**
 * Caller-side reference: durable attachment identity, its resource binding
 * hash (for reuse) and the verified display name from metadata.
 */
data class ChatAttachmentRef(val durableId: String, val sha256: String, val fileName: String) {
    init {
        require(durableId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "invalid attachment durable id" }
        require(Regex("[0-9a-f]{64}").matches(sha256)) { "invalid attachment sha256" }
        require(fileName.none { it == '\r' || it == '\n' || it == '\u0000' }) { "invalid attachment name" }
    }
}
