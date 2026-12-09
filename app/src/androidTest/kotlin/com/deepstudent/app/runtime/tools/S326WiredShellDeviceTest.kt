package com.deepstudent.app.runtime.tools

import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.services.execution.api.ShellTarget
import com.deepstudent.services.runtime.api.RuntimeApprovalState
import com.deepstudent.services.runtime.api.RuntimeState
import com.deepstudent.services.runtime.api.TaskCursor
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class S326WiredShellDeviceTest {
    private val fixture = S326WiredToolDeviceFixture()
    private val app get() = fixture.app
    private val target by lazy {
        ShellTarget.valueOf(requireNotNull(InstrumentationRegistry.getArguments().getString("s326Target"))).also {
            require(it == ShellTarget.LINUX || it == ShellTarget.SHIZUKU)
        }
    }
    private val uid by lazy { requireNotNull(InstrumentationRegistry.getArguments().getString("s326ExpectedUid")).toInt() }
    private val toolName get() = if (target == ShellTarget.LINUX) "builtin-linux_execute" else "builtin-shizuku_execute"

    @Before fun setUp() = runBlocking {
        fixture.start()
        if (target == ShellTarget.SHIZUKU) fixture.authorizeShizuku(uid)
    }

    @After fun tearDown() = fixture.close()

    @Test fun authorizedCommandReturnsActualUidExitAndToolArtifact(): Unit = runBlocking {
        val large = target == ShellTarget.LINUX
        val token = "s326-output-0123456789"
        val body = if (large) "i=0; while [ \"\$i\" -lt 150 ]; do printf '%s\\n' '$token'; i=\$((i+1)); done" else "printf '%s\\n' '$token'"
        val command = "id -u; $body; exit 7"
        withS318FormalChat(app) {
            val peer = peer({ commandFrame(command) }, { s318Sse(s326FinalFrames) })
            val model = model(peer)
            submit(model)
            peer.s326Request(model, toolName)
            val approval = ticket(target = target.name, uid = uid)
            assertTrue(checkNotNull(approval.reviewText).contains("UID $uid"))
            assertTrue(checkNotNull(approval.reviewText).endsWith(command))
            assertEquals(1, peer.requestCount)
            assertTrue(committedToolIds().isEmpty())
            assertTrue(authorizedIds(approval.address.task).isEmpty())
            assertTrue(approve(approval))
            val payload = peer.s326Request(model, toolName).s326ToolResult(CALL)
            val result = if (large) readArtifact(payload) else payload
            assertEquals(JsonValue.text("external"), result["provenance"])
            val receipt = result["data"] as JsonValue.Object
            assertEquals(JsonValue.text(target.name), receipt["target"])
            assertEquals(JsonValue.integer(uid.toLong()), receipt["expectedUid"])
            assertEquals(JsonValue.integer(uid.toLong()), receipt["observedUid"])
            assertEquals(if (large) JsonValue.integer(Process.myUid().toLong()) else JsonValue.Null, receipt["ownerUid"])
            assertEquals(JsonValue.integer(7), receipt["exitCode"])
            assertEquals(JsonValue.text("exited_nonzero"), receipt["status"])
            assertEquals("$uid\n" + List(if (large) 150 else 1) { token }.joinToString("\n", postfix = "\n"), receipt.s326Text("stdout"))
            assertEquals(JsonValue.bool(false), receipt["stdoutTruncated"])
            val owner = await(RuntimeState.COMPLETED)
            assertApprovalRows(owner, approval to RuntimeApprovalState.APPROVED)
            assertEquals(listOf("${approval.address.id.value}.start"), authorizedIds(owner))
            assertEquals(payload, history().blocks.single { it.storage.toolCallId == CALL }.details.toolOutput)
            s326Proof("stage=real-exit target=$target uid=$uid exit=7 artifact=$large task=${owner.taskId.value}")
        }
    }

    @Test fun denyingCommandNeverCreatesMarker(): Unit = runBlocking {
        val marker = marker()
        try {
            withS318FormalChat(app) {
                val peer = peer({ commandFrame("printf forbidden > '${marker.path}'") }, { s318Sse(s326FinalFrames) })
                val model = model(peer)
                submit(model)
                peer.s326Request(model, toolName)
                val approval = ticket(target = target.name, uid = uid)
                assertFalse(marker.exists())
                assertTrue(deny(approval))
                assertEquals(JsonValue.text("DENIED"), peer.s326Request(model, toolName).s326ToolResult(CALL)["error"])
                val owner = await(RuntimeState.COMPLETED)
                assertApprovalRows(owner, approval to RuntimeApprovalState.DENIED)
                assertFalse(approve(approval))
                assertTrue(authorizedIds(owner).isEmpty())
                assertFalse(marker.exists())
                s326Proof("stage=denied target=$target uid=$uid no_marker=true task=${owner.taskId.value}")
            }
        } finally {
            marker.clear()
        }
    }

    @Test fun revokeEndsActualCommandAndChildWithoutContinuation(): Unit = runBlocking {
        val marker = marker()
        val command = "umask 022; sleep 15 & child=\$!; printf '%s %s\\n' \"\$\$\" \"\$child\" > '${marker.path}'; " +
            "wait \"\$child\"; printf late >> '${marker.path}'"
        try {
            withS318FormalChat(app) {
                val peer = peer({ commandFrame(command) })
                val model = model(peer)
                submit(model)
                peer.s326Request(model, toolName)
                val approval = ticket(target = target.name, uid = uid)
                assertFalse(marker.exists())
                assertTrue(approve(approval))
                val pids = withTimeout(8_000) {
                    var pids = marker.processes()
                    while (pids.size != 2) {
                        delay(50)
                        pids = marker.processes()
                    }
                    pids
                }
                assertTrue("both test processes were live before revocation", live(pids).containsAll(pids))
                val runtime = app.runtime()
                assertTrue(runtime.capabilities.revoke(approval.address.task))
                val owner = await(RuntimeState.INTERRUPTED)
                withTimeout(5_000) { while (live(pids).isNotEmpty()) delay(50) }
                assertFalse(marker.read().contains("late"))
                val codes = runtime.ledger.audit(owner, TaskCursor.ZERO, 30).map { it.code.value }
                assertTrue("revoke must be audited", codes.containsAll(listOf("authorized", "revoked", "cancelled")))
                assertTrue(committedToolIds().isEmpty())
                assertTrue(pendingAddresses().isEmpty())
                assertEquals(1, peer.requestCount)
                s326Proof("stage=revoked target=$target uid=$uid stopped_parent_and_child=true task=${owner.taskId.value}")
            }
        } finally {
            marker.clear()
        }
    }

    private fun commandFrame(command: String) = s318Sse(s326ToolCall(toolName, "command", command, CALL))

    private suspend fun readArtifact(reference: JsonValue.Object): JsonValue.Object {
        assertEquals(JsonValue.bool(true), reference["truncated"])
        val storage = app.storage()
        val stored = ByteArrayOutputStream()
        val id = reference.s326Text("attachment_id")
        val record = checkNotNull(storage.attachmentStreams.copyTo(id, stored))
        val bytes = stored.toByteArray()
        assertEquals(reference.s326Text("sha256"), Digests.sha256Hex(bytes))
        assertEquals(reference["bytes"], JsonValue.integer(bytes.size.toLong()))
        assertEquals(record.sha256, Digests.sha256Hex(bytes))
        assertEquals(id, storage.attachments.resolve(ResourceId.parse(reference.s326Text("resource_id")))?.id)
        return JsonValue.parseObject(bytes.toString(Charsets.UTF_8))
    }

    private suspend fun marker(): Marker {
        val name = "dstu-s326-${UUID.randomUUID()}"
        if (target == ShellTarget.SHIZUKU) return Marker("/data/local/tmp/$name", null)
        val generation = checkNotNull(app.environments().state.value.activeGeneration)
        return Marker("/root/$name", File(app.filesDir, "environments/generations/$generation/rootfs/root/$name"))
    }

    private fun live(pids: List<Int>): List<Int> = shell("/system/bin/ps -A -o PID,STAT").lineSequence().mapNotNull { line ->
        val fields = line.trim().split(Regex("\\s+"), limit = 2)
        val pid = fields.first().toIntOrNull() ?: return@mapNotNull null
        val state = fields.getOrNull(1)?.firstOrNull()
        pid.takeIf { it in pids && state != null && state != 'Z' && state != 'X' }
    }.toList()

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        fixture.instrumentation.uiAutomation.executeShellCommand(command),
    ).bufferedReader().use { it.readText() }

    private inner class Marker(val path: String, val file: File?) {
        fun exists(): Boolean = file?.exists() ?: shell("/system/bin/sh -c 'test -e $path && printf yes'").contains("yes")
        fun read(): String = if (file == null) {
            shell("/system/bin/cat $path")
        } else if (file.exists()) {
            file.readText()
        } else {
            ""
        }
        fun processes() = read().lineSequence().firstOrNull().orEmpty().split(' ').mapNotNull(String::toIntOrNull).filter { it > 0 }
        fun clear() {
            if (file == null) shell("/system/bin/rm -f -- $path") else file.delete()
        }
    }

    private companion object {
        const val CALL = "call-s326-device-shell"
    }
}
