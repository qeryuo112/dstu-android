package com.deepstudent.app.runtime.tools

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.app.runtime.ProviderReplayCapture
import com.deepstudent.app.runtime.ProviderReplayPeer
import com.deepstudent.app.runtime.ProviderReplayReply
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.backend.application.tools.ToolLoopOutcome
import com.deepstudent.features.chat.backend.application.tools.toolResultPreview
import com.deepstudent.services.resources.backend.AttachmentService
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import com.deepstudent.services.runtime.api.CapabilityTicket
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeSnapshot
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import com.deepstudent.services.tools.api.ToolBinding
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class S318ArtifactLoopReplayTest {
    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun isolatedTarget() {
        assertEquals("com.deepstudent.app.s2device", targetContext.packageName)
    }

    private fun tempRoot(prefix: String) = Files.createTempDirectory(targetContext.cacheDir.toPath(), prefix).toFile()

    @Test fun inlineAndBlobArtifactsPersistAcrossReopenWhileOverLimitStaysAnError(): Unit = runBlocking {
        val vfsRoot = tempRoot("s318-vfs-")
        val blobsRoot = vfsRoot.resolve("blobs")
        val vfsFile = vfsRoot.resolve("vfs.db")
        val inlineBytes = S318ArtifactTools.smallOutput().canonical().toByteArray(Charsets.UTF_8)
        val blobBytes = S318ArtifactTools.blobOutput().canonical().toByteArray(Charsets.UTF_8)
        val tooLargeBytes = S318ArtifactTools.tooLargeOutput().canonical().toByteArray(Charsets.UTF_8)
        assertEquals(2811, inlineBytes.size)
        assertEquals(1_048_576, blobBytes.size)
        assertEquals(ToolBinding.MAX_OUTPUT_BYTES, blobBytes.size)
        assertEquals(ToolBinding.MAX_OUTPUT_BYTES, S318AttachmentArtifacts.MAX_ARTIFACT_BYTES)
        assertEquals(AttachmentService.INLINE_LIMIT, ToolBinding.MAX_OUTPUT_BYTES)
        assertEquals(blobBytes.size + 1, tooLargeBytes.size)
        val hookRuns = AtomicInteger()
        val checkedRefs = AtomicReference<List<S318StoredReference>?>(null)
        val first = ProviderReplayPeer(
            ProviderReplayReply.sse(
                S318ArtifactFrames.toolCalls(
                    Triple(0, "call-inline" to S318ArtifactTools.SMALL, """{"a":1,"b":2}"""),
                    Triple(1, "call-blob" to S318ArtifactTools.BLOB, """{"a":3,"b":4}"""),
                    Triple(2, "call-too-large" to S318ArtifactTools.TOO_LARGE, """{"a":5,"b":6}"""),
                ),
            ),
        )
        val second = ProviderReplayPeer(ProviderReplayReply.sse(S318ArtifactFrames.stop()))
        val lab = S318ArtifactLab(
            listOf(first, second),
            tempRoot("s318-artifact-lab-"),
            vfsRoot,
            blobsRoot,
            secondRequestCheck = { request ->
                hookRuns.incrementAndGet()
                checkedRefs.set(
                    verifyPersistedBeforeSecondRequest(
                        vfsFile,
                        blobsRoot,
                        checkNotNull(request.body).toString(Charsets.UTF_8),
                        inlineBytes,
                        blobBytes,
                    ),
                )
            },
        )
        try {
            assertEquals(0L, lab.vfs.query("SELECT count(*) FROM files") { it.long(0) }.single())
            assertEquals(0L, lab.vfs.query("SELECT count(*) FROM resources") { it.long(0) }.single())
            val controller = lab.start()
            lab.capture(0)
            assertEquals(1, lab.transport.attempts)

            val tickets = approveThreeCalls(lab)
            val secondRequest = lab.capture(1)
            assertEquals("the second request is the only later HTTP exchange", 2, lab.transport.attempts)
            assertEquals("only two outputs reach the real sink", 2, lab.streams.creates.get())
            assertEquals("the oversized handler still ran", 1, lab.handlerCount(S318ArtifactTools.TOO_LARGE))
            assertEquals("the pre-send check ran exactly once", 1, hookRuns.get())
            assertEquals(
                "the captured request carries exactly the references checked before sending",
                checkNotNull(checkedRefs.get()),
                toolMessageTexts(secondRequest),
            )
            assertEquals(1, lab.secondRequestChecks.get())

            val outcome = lab.awaitOutcome().getOrThrow()
            assertTrue(outcome is ToolLoopOutcome.Completed)
            assertEquals("done", (outcome as ToolLoopOutcome.Completed).finalRound.text)
            assertSecondRequestReferences(secondRequest)

            val terminal = lab.fixture.terminal(controller)
            assertEquals(RuntimeState.COMPLETED, terminal.state)
            assertNull(terminal.ownership.ownerId)
            assertEquals(tickets.first().address.task.generation, terminal.ownership.generation)
            lab.fixture.ticketCleared()
            tickets.forEach { ticket -> assertFalse(lab.fixture.broker.decide(ticket.address, true)) }
            assertApprovals(lab, terminal, tickets)
            assertEquals("the inline handler ran exactly once", 1, lab.handlerCount(S318ArtifactTools.SMALL))
            assertEquals("the blob handler ran exactly once", 1, lab.handlerCount(S318ArtifactTools.BLOB))

            lab.closeOwnerDatabase()
            verifyReopenedArtifacts(lab, secondRequest, blobsRoot)
        } finally {
            try {
                lab.close()
            } finally {
                vfsRoot.deleteRecursively()
            }
        }
    }

    @Test fun realDiskStoreFailureKeepsOnlyTheOriginalIdError(): Unit = runBlocking {
        val vfsRoot = tempRoot("s318-vfs-fail-")
        val blobsRoot = vfsRoot.resolve("blobs")
        Files.write(blobsRoot.toPath(), byteArrayOf(1))
        val first = ProviderReplayPeer(
            ProviderReplayReply.sse(
                S318ArtifactFrames.toolCalls(
                    Triple(0, "call-inline" to S318ArtifactTools.SMALL, """{"a":1,"b":2}"""),
                ),
            ),
        )
        val second = ProviderReplayPeer(ProviderReplayReply.sse(S318ArtifactFrames.stop()))
        val lab = S318ArtifactLab(
            listOf(first, second),
            tempRoot("s318-artifact-fail-lab-"),
            vfsRoot,
            blobsRoot,
        )
        try {
            val controller = lab.start()
            lab.capture(0)
            val ticket = lab.fixture.ticket()
            assertTicketTarget(lab, ticket, RuntimeState.WAITING_APPROVAL)
            assertEquals(1, lab.transport.attempts)
            assertTrue(lab.fixture.broker.decide(ticket.address, true))

            val secondRequest = lab.capture(1)
            val outcome = lab.awaitOutcome().getOrThrow()
            assertTrue(outcome is ToolLoopOutcome.Completed)
            assertEquals("done", (outcome as ToolLoopOutcome.Completed).finalRound.text)

            val messages = JsonValue.parseObject(secondRequest.body)["messages"] as JsonValue.Array
            assertEquals(3, messages.values.size)
            assertEquals("user", textOf(messages.values[0], "role"))
            assertEquals("assistant", textOf(messages.values[1], "role"))
            val calls = (messages.values[1] as JsonValue.Object)["tool_calls"] as JsonValue.Array
            assertEquals(
                "the assistant keeps the original declaration id",
                listOf("call-inline"),
                calls.values.map { ((it as JsonValue.Object)["id"] as JsonValue.Text).value },
            )
            assertEquals("tool", textOf(messages.values[2], "role"))
            assertEquals(S318ArtifactTools.SMALL, textOf(messages.values[2], "name"))
            val refs = toolMessageTexts(secondRequest)
            assertEquals(1, refs.size)
            assertEquals("call-inline", refs.single().callId)
            assertEquals("""{"error":"ARTIFACT_STORE_FAILED"}""", refs.single().text)
            assertNull(refs.single().attachmentId)
            assertNull(refs.single().resourceId)
            assertNull(refs.single().sha256)
            assertEquals("exactly one real store attempt", 1, lab.streams.creates.get())
            assertEquals("the handler ran once", 1, lab.handlerCount(S318ArtifactTools.SMALL))
            assertEquals("no retry request follows the failure", 2, lab.transport.attempts)

            assertEquals(0L, lab.vfs.query("SELECT count(*) FROM files") { it.long(0) }.single())
            assertEquals(0L, lab.vfs.query("SELECT count(*) FROM resources") { it.long(0) }.single())
            assertEquals(0L, lab.vfs.query("SELECT count(*) FROM blobs") { it.long(0) }.single())

            val terminal = lab.fixture.terminal(controller)
            assertEquals(RuntimeState.COMPLETED, terminal.state)
            assertNull(terminal.ownership.ownerId)
            lab.fixture.ticketCleared()
            assertFalse(lab.fixture.broker.decide(ticket.address, true))
            assertApprovals(lab, terminal, listOf(ticket))
        } finally {
            try {
                lab.close()
            } finally {
                vfsRoot.deleteRecursively()
            }
        }
    }

    // ------------------------------------------------------------------ approval walk

    private suspend fun approveThreeCalls(lab: S318ArtifactLab): List<CapabilityTicket> {
        val tickets = ArrayList<CapabilityTicket>()
        for (step in 1..3) {
            val ticket = lab.fixture.ticket()
            assertTicketTarget(lab, ticket, RuntimeState.WAITING_APPROVAL)
            assertEquals("the loop stays on the first HTTP exchange", 1, lab.transport.attempts)
            assertEquals("only earlier approved calls ran", step - 1, totalHandlers(lab))
            tickets.forEach { earlier ->
                assertFalse("an earlier ticket never decides again", lab.fixture.broker.decide(earlier.address, true))
            }
            tickets.forEach { earlier -> assertNotEquals(earlier.address.id, ticket.address.id) }
            if (tickets.isNotEmpty()) {
                assertEquals(tickets.first().address.task.generation, ticket.address.task.generation)
            }
            tickets += ticket
            assertTrue(lab.fixture.broker.decide(ticket.address, true))
        }
        return tickets
    }

    private fun totalHandlers(lab: S318ArtifactLab): Int =
        listOf(S318ArtifactTools.SMALL, S318ArtifactTools.BLOB, S318ArtifactTools.TOO_LARGE).sumOf(lab::handlerCount)

    private suspend fun assertTicketTarget(lab: S318ArtifactLab, ticket: CapabilityTicket, state: RuntimeState) {
        val snapshot = lab.fixture.ledger.snapshot(lab.fixture.taskId)
        assertNotNull(snapshot)
        assertEquals(state, snapshot!!.state)
        assertEquals(lab.fixture.taskId, ticket.address.task.taskId)
        assertEquals(snapshot.ownership.generation, ticket.address.task.generation)
        assertEquals("the ticket is bound to the instrumented App UID", Process.myUid(), ticket.binding.uid)
    }

    private suspend fun assertApprovals(lab: S318ArtifactLab, terminal: RuntimeSnapshot, tickets: List<CapabilityTicket>) {
        val generation = RuntimeTaskGeneration(lab.fixture.taskId, terminal.ownership.generation)
        val rows = lab.fixture.ledger.approvals(generation, null, 10)
        assertEquals(tickets.map { it.address.id }.toSet(), rows.map { it.id }.toSet())
        assertEquals("exactly the expected persisted tickets", tickets.size, rows.size)
        rows.forEach { row ->
            val ticket = tickets.single { it.address.id == row.id }
            assertEquals(ticket.operation, row.operation)
            assertEquals(ticket.binding, checkNotNull(row.binding))
            assertEquals(RuntimeApprovalState.APPROVED, row.state)
        }
        val expectedAudit = tickets.flatMap { listOf(it.operation.value, "APPROVED", "authorized", "returned") }
        assertEquals(expectedAudit, lab.fixture.auditCodes(generation))
    }

    // ------------------------------------------------------------------ references and VFS

    private fun assertSecondRequestReferences(capture: ProviderReplayCapture) {
        val messages = JsonValue.parseObject(capture.body)["messages"] as JsonValue.Array
        assertEquals("the second request carries user, assistant and three tool messages", 5, messages.values.size)
        assertEquals("user", textOf(messages.values[0], "role"))
        assertEquals("assistant", textOf(messages.values[1], "role"))
        listOf(2, 3, 4).forEach { index ->
            assertEquals("index $index is a tool message", "tool", textOf(messages.values[index], "role"))
        }
        assertEquals(
            listOf(S318ArtifactTools.SMALL, S318ArtifactTools.BLOB, S318ArtifactTools.TOO_LARGE),
            listOf(2, 3, 4).map { index -> textOf(messages.values[index], "name") },
        )
        assertEquals(
            listOf("call-inline", "call-blob", "call-too-large"),
            assistantCallIds(capture),
        )
        val refs = toolMessageTexts(capture)
        assertEquals(listOf("call-inline", "call-blob", "call-too-large"), refs.map { it.callId })
        assertReference(refs[0], S318ArtifactTools.smallOutput())
        assertReference(refs[1], S318ArtifactTools.blobOutput())
        assertEquals("""{"error":"OUTPUT_TOO_LARGE"}""", refs[2].text)
        assertNull(refs[2].attachmentId)
        assertNull(refs[2].resourceId)
        assertNull(refs[2].sha256)
        assertNull(refs[2].bytes)
        assertNull(refs[2].preview)
    }

    private fun assertReference(ref: S318StoredReference, output: JsonValue) {
        val canonical = output.canonical()
        val bytes = canonical.toByteArray(Charsets.UTF_8)
        assertEquals(true, ref.truncated)
        assertNotNull(ref.attachmentId)
        assertNotNull(ref.resourceId)
        assertEquals(Digests.sha256Hex(bytes), ref.sha256)
        assertEquals(bytes.size.toLong(), ref.bytes)
        val preview = checkNotNull(ref.preview)
        assertEquals(toolResultPreview(canonical, 2048), preview)
        assertTrue("the preview is an exact prefix", canonical.startsWith(preview))
        val previewBytes = preview.toByteArray(Charsets.UTF_8)
        assertTrue("the preview fits the bound", previewBytes.size <= 2048)
        assertFalse("the preview never contains a replacement character", preview.contains('\uFFFD'))
        assertTrue(
            "the preview round-trips through UTF-8 without splitting a surrogate pair",
            String(previewBytes, Charsets.UTF_8) == preview,
        )
        assertTrue(
            "the preview bytes are an exact prefix of the canonical bytes",
            previewBytes.contentEquals(bytes.copyOf(previewBytes.size)),
        )
        assertTrue("the reference is much smaller than the payload", ref.text.toByteArray(Charsets.UTF_8).size < bytes.size)
    }

    private fun verifyPersistedBeforeSecondRequest(
        vfsFile: File,
        blobsRoot: File,
        requestBody: String,
        inlineBytes: ByteArray,
        blobBytes: ByteArray,
    ): List<S318StoredReference> {
        val refs = toolMessageTexts(requestBody)
        assertEquals(3, refs.size)
        assertEquals(Digests.sha256Hex(inlineBytes), refs[0].sha256)
        assertEquals(inlineBytes.size.toLong(), refs[0].bytes)
        assertEquals(Digests.sha256Hex(blobBytes), refs[1].sha256)
        assertEquals(blobBytes.size.toLong(), refs[1].bytes)
        assertNull(refs[2].attachmentId)
        s318OpenVfs(vfsFile).use { reader ->
            assertEquals(2L, reader.query("SELECT count(*) FROM files") { it.long(0) }.single())
            assertFileIdentity(reader, refs[0], expectedBlobHash = null, expectedSize = inlineBytes.size)
            assertFileIdentity(reader, refs[1], expectedBlobHash = Digests.sha256Hex(blobBytes), expectedSize = blobBytes.size)
            assertResourceRow(reader, checkNotNull(refs[0].resourceId), mode = "inline", dataAbsent = false, externalHash = null)
            assertResourceRow(
                reader,
                checkNotNull(refs[1].resourceId),
                mode = "external",
                dataAbsent = true,
                externalHash = Digests.sha256Hex(blobBytes),
            )
            assertEquals(1L, reader.query("SELECT count(*) FROM blobs") { it.long(0) }.single())
            val blobSha = Digests.sha256Hex(blobBytes)
            val expectedRelative = "${blobSha.take(2)}/$blobSha.bin"
            val row = reader.query("SELECT relative_path,size FROM blobs WHERE hash=?", listOf(sqlText(blobSha))) { value ->
                value.text(0) to value.long(1)
            }.single()
            assertEquals(expectedRelative, row.first)
            assertEquals(blobBytes.size.toLong(), row.second)
            val published = File(blobsRoot, expectedRelative)
            assertTrue("the published blob file exists", published.isFile)
            assertEquals(blobBytes.size.toLong(), published.length())
            assertEquals(blobSha, Digests.sha256Hex(published.readBytes()))
        }
        return refs
    }

    private suspend fun verifyReopenedArtifacts(lab: S318ArtifactLab, capture: ProviderReplayCapture, blobsRoot: File) {
        val refs = toolMessageTexts(capture)
        s318OpenVfs(lab.vfsFile).use { db ->
            val service = AttachmentService(SqlAttachmentRepository(db, blobsRoot, SystemWallClock))
            val inlineBytes = S318ArtifactTools.smallOutput().canonical().toByteArray(Charsets.UTF_8)
            val blobBytes = S318ArtifactTools.blobOutput().canonical().toByteArray(Charsets.UTF_8)
            assertBytes(service, checkNotNull(refs[0].attachmentId), inlineBytes, expectedBlobHash = null)
            assertBytes(service, checkNotNull(refs[1].attachmentId), blobBytes, expectedBlobHash = Digests.sha256Hex(blobBytes))
            assertEquals(
                refs[0].attachmentId,
                service.resolve(ResourceId.parse(checkNotNull(refs[0].resourceId)))?.id,
            )
            assertEquals(
                refs[1].attachmentId,
                service.resolve(ResourceId.parse(checkNotNull(refs[1].resourceId)))?.id,
            )
        }
    }

    private suspend fun assertBytes(service: AttachmentService, id: String, expected: ByteArray, expectedBlobHash: String?) {
        val output = ByteArrayOutputStream()
        val metadata = checkNotNull(service.copyTo(id, output))
        assertArrayEquals(expected, output.toByteArray())
        assertEquals(expected.size.toLong(), metadata.size)
        assertEquals(Digests.sha256Hex(expected), metadata.sha256)
        assertEquals("the persisted blob hash matches the storage mode", expectedBlobHash, metadata.blobHash)
    }

    private fun assertFileIdentity(
        reader: com.deepstudent.platform.database.SqlDatabase,
        ref: S318StoredReference,
        expectedBlobHash: String?,
        expectedSize: Int,
    ) {
        val row = reader.query(
            "SELECT resource_id,sha256,blob_hash,size FROM files WHERE id=?",
            listOf(sqlText(checkNotNull(ref.attachmentId))),
        ) { value ->
            FileIdentity(
                resourceId = value.text(0),
                sha256 = value.text(1),
                blobHash = if (value.isNull(2)) null else value.text(2),
                size = value.long(3),
            )
        }.single()
        assertEquals(ref.resourceId, row.resourceId)
        assertEquals(ref.sha256, row.sha256)
        assertEquals(expectedBlobHash, row.blobHash)
        assertEquals(expectedSize.toLong(), row.size)
    }

    private data class FileIdentity(val resourceId: String, val sha256: String, val blobHash: String?, val size: Long)

    private fun assertResourceRow(
        reader: com.deepstudent.platform.database.SqlDatabase,
        resourceId: String,
        mode: String,
        dataAbsent: Boolean,
        externalHash: String?,
    ) {
        val row = reader.query(
            "SELECT storage_mode,data IS NULL,external_hash FROM resources WHERE id=?",
            listOf(sqlText(resourceId)),
        ) { value ->
            Triple(value.text(0), value.long(1) == 1L, if (value.isNull(2)) null else value.text(2))
        }.single()
        assertEquals(mode, row.first)
        assertEquals(dataAbsent, row.second)
        assertEquals(externalHash, row.third)
    }

    private fun textOf(value: JsonValue, key: String): String = ((value as JsonValue.Object)[key] as? JsonValue.Text)?.value.orEmpty()

    private fun sqlText(value: String) = com.deepstudent.platform.database.SqlValue.Text(value)
}
