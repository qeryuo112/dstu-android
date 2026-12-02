package com.deepstudent.services.resources.data

import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.WorkspaceFileWrite
import kotlinx.coroutines.ensureActive
import java.io.IOException
import kotlin.coroutines.CoroutineContext

/** Owns the precondition and final receipt on the same SQL writer as the workspace CAS. */
internal class WorkspaceWriteReceipt(
    private val expectedSha256: String?,
    private val check: SqlOperations.() -> Unit,
    private val record: SqlOperations.(AttachmentMetadata) -> Unit,
) {
    fun validate(sql: SqlOperations, actualSha256: String) {
        receiptCallback { sql.check() }
        if (expectedSha256 != null && expectedSha256 != actualSha256) corruptAttachment()
    }

    fun save(sql: SqlOperations, written: AttachmentMetadata) = receiptCallback { sql.record(written) }
}

internal fun SqlOperations.registerWorkspaceAware(
    edit: WorkspaceFileWrite?,
    receipt: WorkspaceWriteReceipt?,
    prepared: PreparedBlob,
    context: CoroutineContext,
    faults: ResourceFaults,
    publish: (AttachmentRow?) -> AttachmentMetadata,
): AttachmentMetadata {
    context.ensureActive()
    receipt?.validate(this, prepared.hash)
    val current = edit?.let { workspaceEditRow(it) }
    val existing = attachmentByHash(prepared.hash)
    requireWorkspaceContentOwner(edit, existing)
    val unchanged = current?.takeIf { it.storage.sha256 == prepared.hash }?.metadata()
    if (unchanged != null && receipt == null) return unchanged
    val written = unchanged ?: publish(existing)
    receipt?.save(this, written)
    faults.hit(ResourceCut.BEFORE_COMMIT, prepared.size)
    context.ensureActive()
    return written
}

private fun requireWorkspaceContentOwner(edit: WorkspaceFileWrite?, existing: AttachmentRow?) {
    if (edit != null && existing != null && existing.id != edit.id) resourceConflict()
}

internal class WorkspaceReceiptFailure(val original: Exception) : RuntimeException(original)

/** A consumer's callback failure is not a blob-publication I/O failure. */
private inline fun receiptCallback(block: () -> Unit) {
    try {
        block()
    } catch (failure: IOException) {
        throw WorkspaceReceiptFailure(failure)
    } catch (failure: SecurityException) {
        throw WorkspaceReceiptFailure(failure)
    }
}
