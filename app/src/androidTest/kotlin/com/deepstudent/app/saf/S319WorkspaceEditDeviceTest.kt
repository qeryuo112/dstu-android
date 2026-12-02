package com.deepstudent.app.saf

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.storage.MainStorageResources
import com.deepstudent.features.workspace.api.agent.WorkspaceEditProposal
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalReview
import com.deepstudent.features.workspace.api.agent.WorkspaceProposalState
import com.deepstudent.features.workspace.api.agent.WorkspaceRootKey
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import com.deepstudent.services.resources.api.WorkspaceFileIds
import com.deepstudent.services.resources.api.WorkspaceFileWrite
import com.deepstudent.services.resources.api.workspaceVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class S319WorkspaceEditDeviceTest {
    private val rootA = WorkspaceRootKey("s319-owner-a", "project-a")
    private val rootB = WorkspaceRootKey("s319-owner-b", "project-b")
    private val target = "notes/synthetic.txt"

    @Test fun humanWriteWinsAndAgentProposalSurvivesReopen(): Unit = runBlocking(Dispatchers.IO) {
        withFixture { context ->
            val conflicted = MainStorageResources.open(context).use { storage ->
                val agent = storage.agentWorkspace
                agent.createRoot(rootA)
                val baseline = storage.humanWrite("synthetic.txt", "human-v1")
                agent.bindExisting(rootA, target, baseline.id)
                val proposal = agent.submissions(rootA).propose(target, "proposal-v2".byteInputStream())
                assertEquals(baseline.workspaceVersion(), proposal.expected)
                assertEquals(WorkspaceProposalState.PENDING, proposal.state)
                assertEquals(listOf("INSERT"), storage.changes(baseline.id))

                val human = storage.humanWrite("synthetic.txt", "human-v3", baseline)
                val responseCopy = proposal.copy(expected = human.workspaceVersion())
                val review = agent.review(rootA)
                val receipt = checkNotNull(review.approve(responseCopy.id))
                assertEquals(WorkspaceProposalState.CONFLICT, receipt.state)
                assertEquals(baseline.workspaceVersion(), receipt.expected)
                assertEquals(human.workspaceVersion(), storage.workspaceFiles.stat(baseline.id)?.workspaceVersion())
                assertEquals(listOf("INSERT", "UPDATE"), storage.changes(baseline.id))
                receipt
            }
            MainStorageResources.open(context).use { reopened ->
                val review = reopened.agentWorkspace.review(rootA)
                assertEquals(conflicted, review.get(conflicted.id))
                assertEquals(conflicted, review.approve(conflicted.id))
                assertEquals("proposal-v2", review.stagedText(conflicted))
                assertEquals("human-v3", reopened.workspaceText(conflicted.fileId))
                assertEquals(listOf("INSERT", "UPDATE"), reopened.changes(conflicted.fileId))
            }
        }
    }

    @Test fun rejectionCancellationAndReplayNeverOverwrite(): Unit = runBlocking(Dispatchers.IO) {
        withFixture { context ->
            MainStorageResources.open(context).use { storage ->
                val agent = storage.agentWorkspace
                agent.createRoot(rootA)
                val baseline = storage.humanWrite("synthetic.txt", "baseline")
                agent.bindExisting(rootA, target, baseline.id)
                val submission = agent.submissions(rootA)
                val review = agent.review(rootA)
                val rejected = submission.propose(target, "not approved".byteInputStream())
                val cancelled = submission.propose(target, "cancelled".byteInputStream())
                assertEquals(WorkspaceProposalState.REJECTED, review.reject(rejected.id)?.state)
                assertEquals(WorkspaceProposalState.CANCELLED, review.cancel(cancelled.id)?.state)
                assertEquals(WorkspaceProposalState.REJECTED, review.approve(rejected.id)?.state)
                assertEquals(WorkspaceProposalState.CANCELLED, review.approve(cancelled.id)?.state)
                assertEquals("not approved", review.stagedText(rejected))
                assertEquals("cancelled", review.stagedText(cancelled))
                assertEquals("baseline", storage.workspaceText(baseline.id))
                assertEquals(listOf("INSERT"), storage.changes(baseline.id))

                storage.approveAndReplay(review, submission.propose(target, "accepted".byteInputStream()), listOf("INSERT", "UPDATE"))
                val fresh = submission.propose("notes/new.txt", "new file".byteInputStream())
                assertNull(storage.workspaceFiles.stat(fresh.fileId))
                assertEquals(emptyList<String>(), storage.changes(fresh.fileId))
                storage.approveAndReplay(review, fresh, listOf("INSERT"))
                assertEquals("accepted", storage.workspaceText(baseline.id))
                assertEquals("new file", storage.workspaceText(fresh.fileId))
                assertEquals(fresh.fileId, submission.propose("notes/new.txt", "next content".byteInputStream()).fileId)
            }
        }
    }

    @Test fun projectRulesStayInGrantedLogicalRoot(): Unit = runBlocking(Dispatchers.IO) {
        withFixture { context ->
            MainStorageResources.open(context).use { storage ->
                val agent = storage.agentWorkspace
                agent.createRoot(rootA)
                agent.createRoot(rootB)
                val emoji = "\uD83D\uDE42"
                val prefix = "project A "
                val visible = prefix + emoji.repeat(6000 - prefix.length)
                val a = storage.humanWrite("AGENTS.md", "<!-- hidden -->\n$visible$emoji<ScRiPt>hidden\ntext</SCRIPT>")
                val b = storage.humanWrite("AGENTS.md", "project B only")
                val ordinary = storage.humanWrite("ordinary.txt", "not project instructions")
                agent.bindExisting(rootA, "nested/AGENTS.md", ordinary.id)
                assertNull(agent.readProjectRules(rootA))
                agent.bindExisting(rootA, "AGENTS.md", a.id)
                agent.bindExisting(rootB, "AGENTS.md", b.id)
                assertEquals("$visible…（已截断）", agent.readProjectRules(rootA))
                assertEquals("project B only", agent.readProjectRules(rootB))
                assertThrows(IllegalArgumentException::class.java) { agent.bindExisting(rootA, "AGENTS.md", ordinary.id) }
                assertThrows(IllegalArgumentException::class.java) { agent.bindExisting(rootA, "notes/alias.txt", b.id) }
                for (key in listOf("../note.txt", "/note.txt", ".private/note.txt", "notes/SeCrEtS/a.txt", "notes//a.txt")) {
                    assertThrows(IllegalArgumentException::class.java) { agent.bindExisting(rootA, key, ordinary.id) }
                }
                val proposal = agent.submissions(rootB).propose("notes/new.txt", "root B draft".byteInputStream())
                val misbound = rootB.copy(owner = rootA.owner)
                assertNull(agent.readProjectRules(misbound))
                assertDenied(agent.review(misbound), proposal.id)
                assertDenied(agent.review(rootA), proposal.id)
                assertEquals("root B draft", agent.review(rootB).stagedText(proposal))
                assertNull(storage.workspaceFiles.stat(proposal.fileId))
            }
        }
    }

    private suspend fun <T> withFixture(block: suspend (ContextWrapper) -> T): T {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = Files.createTempDirectory(base.cacheDir.toPath(), "s319-").toFile()
        val context = object : ContextWrapper(base) {
            override fun getFilesDir() = directory
        }
        return try {
            block(context)
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun MainStorageResources.humanWrite(
        name: String,
        value: String,
        previous: AttachmentMetadata? = null,
    ): AttachmentMetadata {
        val bytes = value.toByteArray()
        val request = WorkspaceFileWrite(
            previous?.id ?: WorkspaceFileIds.create(),
            StreamAttachmentRequest(name, "text/plain", bytes.size.toLong()),
            previous?.workspaceVersion(),
        )
        return workspaceFiles.write(request, bytes.inputStream())
    }

    private suspend fun MainStorageResources.approveAndReplay(
        review: WorkspaceProposalReview,
        proposal: WorkspaceEditProposal,
        expected: List<String>,
    ) {
        val receipt = checkNotNull(review.approve(proposal.id))
        assertEquals(WorkspaceProposalState.APPLIED, receipt.state)
        assertEquals(checkNotNull(workspaceFiles.stat(receipt.fileId)).workspaceVersion(), checkNotNull(receipt.committed))
        assertEquals(expected, changes(receipt.fileId))
        assertEquals(receipt, review.approve(proposal.id))
        assertEquals(expected, changes(receipt.fileId))
    }

    private suspend fun MainStorageResources.workspaceText(id: String): String = ByteArrayOutputStream().also {
        checkNotNull(workspaceFiles.read(id, it))
    }.toString(Charsets.UTF_8.name())

    private suspend fun WorkspaceProposalReview.stagedText(proposal: WorkspaceEditProposal): String = ByteArrayOutputStream().also {
        assertEquals(proposal.id, readStaged(proposal.id, it)?.id)
    }.toString(Charsets.UTF_8.name())

    private suspend fun assertDenied(review: WorkspaceProposalReview, proposalId: String) {
        val output = ByteArrayOutputStream()
        assertNull(review.get(proposalId))
        assertNull(review.readStaged(proposalId, output))
        assertEquals(0, output.size())
        assertNull(review.approve(proposalId))
        assertNull(review.reject(proposalId))
        assertNull(review.cancel(proposalId))
    }

    private fun MainStorageResources.changes(id: String): List<String> = databaseForSync().query(
        "SELECT operation FROM __change_log WHERE table_name='files' AND record_id=? ORDER BY id",
        listOf(SqlValue.Text(id)),
    ) { it.text(0) }
}
