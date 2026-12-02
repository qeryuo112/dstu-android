package com.deepstudent.app.storage.agentworkspace

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.features.workspace.backend.agent.ProjectRulesText
import com.deepstudent.services.resources.api.WorkspaceFileIds
import com.deepstudent.services.resources.api.WorkspaceFiles
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

internal suspend fun readWorkspaceRules(files: WorkspaceFiles, boundFile: (String) -> String?): String? {
    val context = currentCoroutineContext()
    context.ensureActive()
    val id = boundFile(ProjectRulesText.FILE_NAME)?.takeIf(WorkspaceFileIds::isOwned) ?: return null
    val version = files.stat(id) ?: return null
    if (version.size !in 0L..ProjectRulesText.MAX_INPUT_BYTES.toLong()) return null
    val output = BoundedRulesOutput()
    val read = try {
        files.read(id, output) { context.ensureActive() }
    } catch (failure: DstuException) {
        if (failure.error.code == "ATTACHMENT_CORRUPT" || output.exceeded) return null
        throw failure
    }
    if (version != read || version != files.stat(id)) return null
    return ProjectRulesText.decode(output.bytes())
}

private class BoundedRulesOutput : OutputStream() {
    private val data = ByteArrayOutputStream()
    var exceeded = false
        private set

    override fun write(value: Int) {
        reserve(1)
        data.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        reserve(length)
        data.write(bytes, offset, length)
    }

    fun bytes(): ByteArray = data.toByteArray()

    private fun reserve(length: Int) {
        if (length > ProjectRulesText.MAX_INPUT_BYTES - data.size()) {
            exceeded = true
            throw IOException("workspace instructions exceed the byte limit")
        }
    }
}
