package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.id.Digests
import com.deepstudent.features.chat.backend.application.tools.ToolArtifactRef
import com.deepstudent.features.chat.backend.application.tools.ToolArtifactSink
import com.deepstudent.services.resources.api.AttachmentStreams
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayInputStream

/**
 * Saves one tool result through the local VFS before the loop receives its reference.
 *
 * The full original bytes are streamed with their exact size, the stream is closed by this call,
 * and the returned reference is only built after the stored metadata matches the bytes that were
 * handed in. Cancellation is never converted into a reference.
 */
class S318AttachmentArtifacts(private val streams: AttachmentStreams, private val limitBytes: Int = MAX_ARTIFACT_BYTES) :
    ToolArtifactSink {
    init {
        require(limitBytes in 1..MAX_ARTIFACT_BYTES) { "invalid tool artifact limit" }
    }

    override suspend fun store(bytes: ByteArray): ToolArtifactRef {
        require(bytes.size <= limitBytes) { "tool artifact exceeds the size limit" }
        val original = bytes.copyOf()
        val sha256 = Digests.sha256Hex(original)
        val metadata = ByteArrayInputStream(original).use { input ->
            streams.createStream(
                StreamAttachmentRequest(ARTIFACT_NAME, ARTIFACT_MEDIA_TYPE, original.size.toLong()),
                input,
            )
        }
        currentCoroutineContext().ensureActive()
        check(metadata.sha256 == sha256) { "stored artifact hash mismatch" }
        check(metadata.size == original.size.toLong()) { "stored artifact size mismatch" }
        check(metadata.id.isNotEmpty() && metadata.resourceId.value.isNotEmpty()) {
            "stored artifact identity missing"
        }
        return ToolArtifactRef(metadata.id, metadata.resourceId.value, metadata.sha256, metadata.size)
    }

    companion object {
        const val MAX_ARTIFACT_BYTES = 1_048_576
        private const val ARTIFACT_NAME = "tool-result.json"
        private const val ARTIFACT_MEDIA_TYPE = "application/json"
    }
}
