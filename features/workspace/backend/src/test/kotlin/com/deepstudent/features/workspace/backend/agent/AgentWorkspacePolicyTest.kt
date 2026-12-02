package com.deepstudent.features.workspace.backend.agent

import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.services.resources.api.AttachmentMetadata
import com.deepstudent.services.resources.api.AttachmentStorage
import com.deepstudent.services.resources.api.AttachmentTimes
import com.deepstudent.services.resources.api.WorkspaceFileIds
import com.deepstudent.services.resources.api.workspaceVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentWorkspacePolicyTest {
    @Test fun onlyOrdinaryRelativeLogicalKeysAreAccepted() {
        val invalid = listOf(
            "", "/notes.txt", "C:/notes.txt", "docs\\notes.txt", ".", "..", "docs/../notes.txt", "docs/./notes.txt",
            "docs//notes.txt", "docs/", ".private/notes.txt", "docs/.private", "CrEdEnTiAlS/notes.txt",
            "docs/SECRETS/notes.txt", "docs/Tokens", "NODE_MODULES/notes.txt", "docs/not\nallowed.txt",
            "docs/not\u0085allowed.txt", "docs/not\u200Dallowed.txt", "docs/not\uDB40\uDC01allowed.txt",
        )
        invalid.forEach { path -> assertThrows(IllegalArgumentException::class.java) { requireWorkspacePath(path) } }
        assertEquals("资料/notes.txt", requireWorkspacePath("资料/notes.txt"))
        assertEquals("AGENTS.md", requireWorkspacePath("AGENTS.md"))
    }

    @Test fun rulesUseFrozenCodePointBoundaryAndRejectMalformedUtf8() {
        val emoji = "\uD83D\uDE42"
        val start = "project "
        val boundary = start + emoji.repeat(6000 - start.length)
        val input = " \u0085<!-- discarded\ntext -->$boundary<ScRiPt type='text/plain'>example\ntext</sCrIpT>"
        assertEquals(boundary, ProjectRulesText.decode(input.toByteArray()))
        assertEquals("$boundary…（已截断）", ProjectRulesText.decode("$input$emoji".toByteArray()))
        assertNull(ProjectRulesText.decode(byteArrayOf(0x61, 0xC3.toByte(), 0x28)))
    }

    @Test fun writeRequestAlwaysCarriesTheVersionCapturedAtProposalTime() {
        val id = WorkspaceFileIds.create()
        val first = AttachmentMetadata(
            id,
            ResourceId.parse("res_s319_fixture"),
            "human.txt",
            "text/plain",
            AttachmentStorage(8, "1".repeat(64), null),
            AttachmentTimes("first", "first", null),
        )
        val target = WorkspaceProposalTarget.capture(id) { first }
        val newer = first.copy(storage = first.storage.copy(sha256 = "2".repeat(64)), times = first.times.copy(updatedAt = "second"))
        val request = target.writeRequest("ordinary/draft.txt", 9)
        assertEquals(id, request.id)
        assertEquals("human.txt", request.source.name)
        assertEquals(first.workspaceVersion(), request.expected)
        assertNotEquals(newer.workspaceVersion(), request.expected)
        assertNull(
            WorkspaceProposalTarget.capture(null) {
                error("unbound paths must not stat a resource")
            }.writeRequest("new.txt", 0).expected,
        )
    }
}
