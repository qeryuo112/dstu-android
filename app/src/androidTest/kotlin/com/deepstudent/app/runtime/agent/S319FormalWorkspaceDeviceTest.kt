package com.deepstudent.app.runtime.agent

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.DstuApplication
import com.deepstudent.app.runtime.tools.S318FormalChatToolLoopFixture
import com.deepstudent.app.runtime.tools.S318LoopFrames
import com.deepstudent.app.runtime.tools.expectedFormalChatTools
import com.deepstudent.app.runtime.tools.s318Request
import com.deepstudent.app.runtime.tools.s318Sse
import com.deepstudent.app.runtime.tools.withS318FormalChat
import com.deepstudent.app.storage.MainStorageResources
import com.deepstudent.app.storage.agentworkspace.PROPOSALS
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.workspace.api.agent.WorkspaceEditProposal
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalReview
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalState
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.api.WorkspaceFileIds
import com.deepstudent.services.resources.api.WorkspaceFileWrite
import com.deepstudent.services.resources.api.workspaceVersion
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class S319FormalWorkspaceDeviceTest {
    private lateinit var app: DstuApplication

    @Before
    fun requireIsolatedApp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.deepstudent.app.s2device", target.packageName)
        app = DstuApplication.from(target)
        assertEquals("com.deepstudent.app.s2device", app.packageName)
    }

    @Test fun boundProjectRulesAndToolProposalRequireSeparateReview(): Unit = runBlocking(Dispatchers.IO) {
        withS318FormalChat(app) {
            val storage = app.storage()
            val project = storage.bindProject(sessionId)
            val peer = workspacePeer()
            val model = model(peer)
            submit(model)
            val first = peer.s318Request(model, ::assertWorkspaceAdvertisement)
            assertProjectRules(first)
            val pending = ticket()
            val digest = Digests.sha256HexUtf8("workspace.root\u0000$sessionId\u0000project")
            assertEquals("workspace.$digest", pending.binding.resource.value)
            assertEquals(listOf(pending.address), pendingAddresses())
            assertTrue(committedToolIds().isEmpty())
            assertEquals(1, peer.requestCount)
            assertEquals(0L, storage.proposalCount(sessionId))
            assertEquals(project.original, storage.fileText(project.file.id))

            storage.humanWrite("AGENTS.md", "later instructions:$sessionId", project.rules)
            assertTrue(approve(pending))
            val next = peer.s318Request(model, ::assertWorkspaceAdvertisement)
            assertEquals(first["tools"], next["tools"])
            assertEquals(first.objects("messages"), next.objects("messages").take(first.objects("messages").size))
            val owner = await(RuntimeState.COMPLETED)
            assertApprovalRows(owner, pending to RuntimeApprovalState.APPROVED)
            assertEquals(2, peer.requestCount)
            val id = pendingProposalId(next)
            val beforeReview = checkNotNull(project.review.get(id))
            assertEquals(WorkspaceProposalState.PENDING, beforeReview.state)
            assertEquals(project.file.id, beforeReview.fileId)
            assertEquals(project.file.workspaceVersion(), beforeReview.expected)
            assertEquals(project.original, storage.fileText(project.file.id))

            val edited = "human-wins:$sessionId"
            val human = storage.humanWrite(PATH, edited, project.file)
            assertEquals(WorkspaceProposalState.CONFLICT, project.review.approve(id)?.state)
            assertEquals(human.workspaceVersion(), storage.workspaceFiles.stat(project.file.id)?.workspaceVersion())
            assertEquals(edited, storage.fileText(project.file.id))
            assertEquals(DRAFT, project.review.stagedText(id))
        }
    }

    @Test fun unboundSessionCannotSeeOrCallWorkspaceTool(): Unit = runBlocking(Dispatchers.IO) {
        withS318FormalChat(app) {
            val storage = app.storage()
            val otherId = "sess_s319_other_${UUID.randomUUID()}"
            val otherProject = storage.bindProject(otherId)
            storage.seedSession(sessionId)
            val unbound = app.agentWorkspace(sessionId)
            assertFalse(unbound.isSelected())
            val peer = workspacePeer()
            val model = model(peer)
            submit(model)
            val first = peer.s318Request(model)
            assertFalse(first.systemPrompt().contains("<project_agents_instructions>"))
            assertFalse(first.systemPrompt().contains("项目"))
            val next = peer.s318Request(model)
            val owner = await(RuntimeState.COMPLETED)
            assertRejectedToolResult(next, "TOOL_NOT_ADVERTISED")
            assertApprovalRows(owner)
            assertTrue(pendingAddresses().isEmpty())
            assertTrue(authorizedIds(owner).isEmpty())
            assertFalse(unbound.isSelected())
            assertEquals(0L, storage.proposalCount(sessionId))
            assertEquals(0L, storage.proposalCount(otherId))
            assertEquals(otherProject.original, storage.fileText(otherProject.file.id))
        }
    }

    @Test fun rejectedOrCancelledProposalPreservesFile(): Unit = runBlocking(Dispatchers.IO) {
        withS318FormalChat(app) {
            val storage = app.storage()
            val project = storage.bindProject(sessionId)
            val peer = workspacePeer()
            val model = model(peer)
            submit(model)
            peer.s318Request(model, ::assertWorkspaceAdvertisement)
            val pending = ticket()
            assertTrue(deny(pending))
            val next = peer.s318Request(model, ::assertWorkspaceAdvertisement)
            val owner = await(RuntimeState.COMPLETED)
            assertRejectedToolResult(next, "DENIED")
            assertApprovalRows(owner, pending to RuntimeApprovalState.DENIED)
            assertTrue(authorizedIds(owner).isEmpty())
            assertEquals(0L, storage.proposalCount(sessionId))
            assertEquals(project.original, storage.fileText(project.file.id))
        }
        assertReviewDecision(WorkspaceProposalState.REJECTED, WorkspaceProposalReview::reject)
        assertReviewDecision(WorkspaceProposalState.CANCELLED, WorkspaceProposalReview::cancel)
    }

    @Test fun textOnlyModelDoesNotAdvertiseWorkspaceToolForSelectedProject(): Unit = runBlocking(Dispatchers.IO) {
        withS318FormalChat(app) {
            app.storage().bindProject(sessionId)
            val peer = peer({ s318Sse(S318LoopFrames.stop()) })
            val model = model(peer, supportsTools = false)
            submit(model)
            assertProjectRules(peer.s318Request(model) { assertNull(it) })
            assertApprovalRows(await(RuntimeState.COMPLETED))
            assertEquals(1, peer.requestCount)
            assertTrue(committedToolIds().isEmpty())
        }
    }

    private suspend fun assertReviewDecision(
        state: WorkspaceProposalState,
        decide: (WorkspaceProposalReview, String) -> WorkspaceEditProposal?,
    ) = withS318FormalChat(app) {
        val storage = app.storage()
        val project = storage.bindProject(sessionId)
        val peer = workspacePeer()
        val model = model(peer)
        submit(model)
        peer.s318Request(model, ::assertWorkspaceAdvertisement)
        val pending = ticket()
        assertTrue(approve(pending))
        val next = peer.s318Request(model, ::assertWorkspaceAdvertisement)
        assertApprovalRows(await(RuntimeState.COMPLETED), pending to RuntimeApprovalState.APPROVED)
        val id = pendingProposalId(next)
        assertEquals(WorkspaceProposalState.PENDING, project.review.get(id)?.state)
        assertEquals(state, decide(project.review, id)?.state)
        assertEquals(state, project.review.get(id)?.state)
        assertEquals(state, project.review.approve(id)?.state)
        assertEquals(DRAFT, project.review.stagedText(id))
        assertEquals(1L, storage.proposalCount(sessionId))
        assertEquals(project.original, storage.fileText(project.file.id))
    }

    private suspend fun S318FormalChatToolLoopFixture.pendingProposalId(request: JsonValue.Object): String {
        val payload = toolResult(request, error = null)
        assertEquals(setOf("proposalId", "state"), payload.keys().toSet())
        assertEquals("PENDING", payload.text("state"))
        return payload.text("proposalId")
    }

    private suspend fun S318FormalChatToolLoopFixture.assertRejectedToolResult(request: JsonValue.Object, code: String) {
        assertEquals(JsonValue.obj("error" to JsonValue.text(code)), toolResult(request, code))
    }

    private suspend fun S318FormalChatToolLoopFixture.toolResult(request: JsonValue.Object, error: String?): JsonValue.Object {
        val tool = request.objects("messages").single { it.text("role") == "tool" }
        assertEquals(CALL, tool.text("tool_call_id"))
        assertEquals(TOOL, tool.text("name"))
        val payload = JsonValue.parseObject(tool.text("content"))
        val saved = history().blocks.single { it.type == "mcp_tool" }
        assertEquals(CALL, saved.storage.toolCallId)
        assertEquals(TOOL, saved.details.toolName)
        assertEquals(error, saved.details.error)
        assertEquals(payload, saved.details.toolOutput)
        return payload
    }

    private fun S318FormalChatToolLoopFixture.workspacePeer() = peer(
        { s318Sse(workspaceFrames()) },
        { s318Sse(S318LoopFrames.stop()) },
    )

    private suspend fun MainStorageResources.seedSession(sessionId: String) {
        val now = Instant.now().toString()
        chatRepository.save(ChatConversation(ChatSession(sessionId, "general_chat", now, now), emptyList(), emptyList()))
    }

    private suspend fun MainStorageResources.bindProject(sessionId: String): BoundProject {
        seedSession(sessionId)
        val workspace = app.agentWorkspace(sessionId)
        assertFalse(workspace.isSelected())
        workspace.select()
        assertTrue(app.agentWorkspace(sessionId).isSelected())
        val rulesText = "<!-- hidden-comment $sessionId -->\n项目 & <规则> 🙂<script>hidden-script</script>"
        val original = "original-vfs-text:$sessionId"
        val rules = humanWrite("AGENTS.md", rulesText)
        val file = humanWrite(PATH, original)
        workspace.bindExisting("AGENTS.md", rules.id)
        workspace.bindExisting(PATH, file.id)
        return BoundProject(workspace.review(), file, rules, original)
    }

    private suspend fun MainStorageResources.humanWrite(
        name: String,
        text: String,
        previous: AttachmentMetadata? = null,
    ): AttachmentMetadata {
        val bytes = text.encodeToByteArray()
        val request = WorkspaceFileWrite(
            previous?.id ?: WorkspaceFileIds.create(),
            StreamAttachmentRequest(name, "text/plain", bytes.size.toLong()),
            previous?.workspaceVersion(),
        )
        return workspaceFiles.write(request, bytes.inputStream())
    }

    private suspend fun MainStorageResources.fileText(id: String) = ByteArrayOutputStream().also {
        checkNotNull(workspaceFiles.read(id, it))
    }.toString(Charsets.UTF_8.name())

    private suspend fun WorkspaceProposalReview.stagedText(id: String) = ByteArrayOutputStream().also {
        assertEquals(id, readStaged(id, it)?.id)
    }.toString(Charsets.UTF_8.name())

    private fun MainStorageResources.proposalCount(sessionId: String): Long = databaseForSync().query(
        "SELECT COUNT(*) FROM $PROPOSALS WHERE owner=? AND root_id='project'",
        listOf(SqlValue.Text(sessionId)),
    ) { it.long(0) }.single()

    private class BoundProject(
        val review: WorkspaceProposalReview,
        val file: AttachmentMetadata,
        val rules: AttachmentMetadata,
        val original: String,
    )

    private companion object {
        const val TOOL = "builtin-workspace_propose_edit"
        const val CALL = "call-s319"
        const val PATH = "synthetic.txt"
        const val DRAFT = "model-draft"

        fun workspaceFrames(): List<String> {
            val arguments = JsonValue.obj("relativePath" to JsonValue.text(PATH), "content" to JsonValue.text(DRAFT))
            return listOf(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$CALL","type":"function","function":{"name":"$TOOL","arguments":${
                    JsonValue.text(arguments.literal()).literal()
                }}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                "[DONE]",
            )
        }

        fun assertWorkspaceAdvertisement(tools: JsonValue?) {
            val advertised = (tools as JsonValue.Array).values
            assertEquals(expectedFormalChatTools(), advertised.filterIndexed { index, _ -> index != 1 })
            val workspace = advertised[1] as JsonValue.Object
            assertEquals("function", workspace.text("type"))
            val function = workspace["function"] as JsonValue.Object
            assertEquals(TOOL, function.text("name"))
            val schema = function["parameters"] as JsonValue.Object
            assertEquals("object", schema.text("type"))
            assertEquals(JsonValue.bool(false), schema["additionalProperties"])
            assertEquals(JsonValue.array(listOf("relativePath", "content").map(JsonValue::text)), schema["required"])
            val properties = schema["properties"] as JsonValue.Object
            assertEquals(setOf("relativePath", "content"), properties.keys().toSet())
            assertTrue(properties.asMap().values.all { (it as JsonValue.Object).text("type") == "string" })
        }

        fun assertProjectRules(request: JsonValue.Object) {
            val system = request.systemPrompt()
            val block = "<project_agents_instructions>\n项目 &amp; &lt;规则&gt; 🙂\n</project_agents_instructions>"
            assertTrue(system.contains("</response_language>\n\n$block\n\n<citation_rules>"))
            assertFalse(system.contains("hidden-comment"))
            assertFalse(system.contains("hidden-script"))
        }

        fun JsonValue.Object.systemPrompt(): String = objects("messages").single { it.text("role") == "system" }.text("content")

        fun JsonValue.Object.objects(key: String): List<JsonValue.Object> = (this[key] as JsonValue.Array).values.map {
            it as JsonValue.Object
        }

        fun JsonValue.Object.text(key: String): String = (this[key] as JsonValue.Text).value
    }
}
