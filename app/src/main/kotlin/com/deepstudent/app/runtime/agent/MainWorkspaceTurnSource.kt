package com.deepstudent.app.runtime.agent

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationSlot
import com.deepstudent.features.workspace.api.agent.AgentWorkspace
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalSubmission
import com.deepstudent.features.workspace.api.agent.WorkspaceRootKey
import com.deepstudent.features.workspace.backend.agent.requireWorkspacePath
import com.deepstudent.services.tools.api.ToolAccess
import com.deepstudent.services.tools.api.ToolDescriptor
import com.deepstudent.services.tools.api.ToolHandler
import com.deepstudent.services.tools.api.ToolHandlerResult
import com.deepstudent.services.tools.api.ToolPolicy
import com.deepstudent.services.tools.api.ToolProvenance
import com.deepstudent.services.tools.api.ToolSchema
import com.deepstudent.services.tools.api.ToolSensitivity
import com.deepstudent.services.tools.api.ToolTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class MainWorkspaceTurnSource(private val workspace: AgentWorkspace) : MainChatTurnSource {
    override suspend fun capture(plan: ChatGenerationPlan, slot: ChatGenerationSlot): MainChatTurnFeatures = withContext(Dispatchers.IO) {
        val sessionId = plan.request.sessionId
        if (plan.history?.turn?.conversation?.session?.id != sessionId) return@withContext MainChatTurnFeatures.EMPTY
        val root = chatWorkspaceRoot(sessionId)
        if (!workspace.containsRoot(root)) return@withContext MainChatTurnFeatures.EMPTY
        MainChatTurnFeatures(
            workspace.readProjectRules(root),
            scopedTools = listOf(workspaceProposalTool(root, workspace.submissions(root))),
        )
    }
}

private fun workspaceProposalTool(root: WorkspaceRootKey, submission: WorkspaceProposalSubmission) = MainScopedChatTool(
    workspaceProposalDescriptor,
    "workspace." + Digests.sha256HexUtf8("workspace.root\u0000${root.owner}\u0000${root.rootId}"),
) {
    ToolHandler { arguments ->
        withContext(Dispatchers.IO) {
            val input = arguments as JsonValue.Object
            val relativePath = (input[RELATIVE_PATH] as JsonValue.Text).value
            val content = (input[CONTENT] as JsonValue.Text).value
            val proposal = content.byteInputStream().use { submission.propose(relativePath, it) }
            ToolHandlerResult.Success(
                JsonValue.obj("proposalId" to JsonValue.text(proposal.id), "state" to JsonValue.text(proposal.state.name)),
            )
        }
    }
}

private const val RELATIVE_PATH = "relativePath"
private const val CONTENT = "content"

private val workspaceProposalDescriptor = ToolDescriptor(
    name = "builtin-workspace_propose_edit",
    owner = "workspace",
    version = 1,
    description = "Stage a text edit proposal in the selected project. A separate human review is required to apply it.",
    input = ToolSchema.requiredTextObject(mapOf(RELATIVE_PATH to 1..1_024, CONTENT to 0..65_536)) { key, value ->
        key != RELATIVE_PATH || isWorkspacePath(value)
    },
    policy = ToolPolicy("workspace.propose_edit", setOf(ToolTarget.APP), ToolAccess.WRITE, ToolSensitivity.MEDIUM, ToolProvenance.LOCAL),
)

private fun isWorkspacePath(value: String): Boolean = try {
    requireWorkspacePath(value)
    true
} catch (_: IllegalArgumentException) {
    false
}
