package com.deepstudent.features.workspace.backend.agent

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.api.WorkspaceFileIds
import com.deepstudent.services.resources.api.WorkspaceFileVersion
import com.deepstudent.services.resources.api.WorkspaceFileWrite
import com.deepstudent.services.resources.api.workspaceVersion

private val drivePrefix = Regex("^[A-Za-z]:")
private val protectedSegments = setOf("credentials", "secrets", "tokens", "node_modules")

/** A logical key stays an exact relative string. It is never normalized to a filesystem path. */
fun requireWorkspacePath(path: String): String {
    require('\\' !in path && !drivePrefix.containsMatchIn(path)) { "invalid workspace path" }
    require(path.split('/').all(::allowedSegment)) { "invalid workspace path" }
    return path
}

private fun allowedSegment(part: String): Boolean =
    part.isNotEmpty() && !part.startsWith('.') && part.lowercase() !in protectedSegments && part.codePoints().noneMatch(::unsafeCodePoint)

private fun unsafeCodePoint(code: Int): Boolean = Character.isISOControl(code) ||
    Character.getType(code) == Character.FORMAT.toInt() || Character.getType(code) == Character.SURROGATE.toInt()

/** Only a storage-owned snapshot seeds the public submission; review takes only a proposal ID. */
class WorkspaceProposalTarget(val id: String, val expected: WorkspaceFileVersion?, val mediaType: String) {
    fun writeRequest(relativePath: String, stagedSize: Long): WorkspaceFileWrite {
        val name = expected?.displayName ?: relativePath.substringAfterLast('/')
        return WorkspaceFileWrite(id, StreamAttachmentRequest(name, mediaType, stagedSize), expected)
    }

    companion object {
        fun capture(boundId: String?, stat: (String) -> AttachmentMetadata?): WorkspaceProposalTarget {
            if (boundId == null) return WorkspaceProposalTarget(WorkspaceFileIds.create(), null, "application/octet-stream")
            require(WorkspaceFileIds.isOwned(boundId)) { "not an owned workspace file" }
            val row = stat(boundId) ?: throw DstuException(DstuError.notFound("ATTACHMENT_NOT_FOUND", "attachment not found"))
            return WorkspaceProposalTarget(boundId, row.workspaceVersion(), row.mediaType)
        }
    }
}
