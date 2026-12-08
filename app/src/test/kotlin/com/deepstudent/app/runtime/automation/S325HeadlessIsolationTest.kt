package com.deepstudent.app.runtime.automation

import com.deepstudent.app.runtime.MainGenerationAttachments
import com.deepstudent.app.runtime.goal.s323Model
import com.deepstudent.app.runtime.goal.s323Text
import com.deepstudent.app.runtime.goal.s323Tool
import com.deepstudent.app.runtime.goal.withS323GoalRuntime
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatModelConfirmation
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class S325HeadlessIsolationTest {
    private val root = Files.createTempDirectory("s325-headless-resources").toFile()

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun attachmentIsRejectedBeforeConsultingTheResourcePort() = runBlocking {
        val preparations = AtomicInteger()
        withS323GoalRuntime(
            root,
            replies = listOf(s323Text("unexpected attachment reply")),
            attachments = MainGenerationAttachments { _, _ ->
                preparations.incrementAndGet()
                null
            },
        ) { fixture, _ ->
            val sessionId = AutomationSessions.sessionId(s325Request("isolated attachment check"))
            val attachment = DraftAttachmentReference(ResourceId.parse("res_s325_private"), "attachment_s325", "a".repeat(64))
            val task = fixture.ports.generation.submit(
                ChatGenerationRequest(
                    requestId = "s325_attachment_isolation",
                    sessionId = sessionId,
                    revision = null,
                    intent = ChatGenerationIntent.Send("isolated attachment check"),
                    models = listOf(s323Model()),
                    attachments = ChatAttachmentOptions(listOf(attachment), images = false, audio = false),
                ),
            )
            fixture.drain()

            assertEquals("INVALID_CONFIGURATION", fixture.generationFailureCode)
            assertEquals(RuntimeState.FAILED, fixture.controller.snapshot(task.taskId)?.state)
            assertEquals(0, preparations.get())
            assertEquals(0, fixture.network.requests)
        }
    }

    @Test
    fun unadvertisedToolProducesAnErrorWithoutAnApproval() = runBlocking {
        val replies = listOf(s323Tool("builtin-script_echo", """{"text":"isolated"}"""), s323Text("no tool executed"))
        withS323GoalRuntime(root, replies) { fixture, peers ->
            val result = MainAutomationAgent(fixture.ports.generation).run(s325Request("isolated tool check"))
            fixture.drain()

            assertEquals(fixture.generationFailureCode, AutomationAgentStatus.SUCCEEDED, result.status)
            assertEquals("no tool executed", result.summary)
            assertEquals(2, fixture.network.requests)
            assertTrue(peers[1].captured().body.contains("TOOL_NOT_ADVERTISED"))
            assertTrue(fixture.broker.pending().first().isEmpty())
        }
    }

    @Test
    fun overflowingAutomationHistoryDoesNotSummarizeOrFlush() = runBlocking {
        val memory = S325HeadlessMemory()
        withS323GoalRuntime(
            root,
            replies = listOf(s323Text("unexpected compaction reply")),
            memoryNotes = memory,
            enableCompaction = true,
            seedIfEmpty = false,
        ) { fixture, _ ->
            val normal = s323Model()
            val model = ChatGenerationModel(
                normal.modelId,
                normal.configId,
                normal.route,
                confirmation = ChatModelConfirmation("https://s323.example.test/v1", normal.modelId, 8_192, inputLimit = 4_150),
            )
            val input = s325Request("automation overflow check", mode = AutomationAgentMode.NAMED).copy(model = model)
            val sessionId = AutomationSessions.sessionId(input)
            seedHistory(fixture.chat, sessionId)
            val result = MainAutomationAgent(fixture.ports.generation).run(input)
            fixture.drain()

            assertEquals("CONTEXT_WINDOW_EXCEEDED", fixture.generationFailureCode)
            assertEquals(AutomationAgentStatus.FAILED, result.status)
            assertEquals(0, fixture.network.requests)
            assertEquals(0, memory.searches.get())
            assertEquals(0L, fixture.chat.query("SELECT COUNT(*) FROM chat_v2_compactions") { it.long(0) }.single())
            val flushLedger = fixture.chat.query(
                "SELECT COUNT(*) FROM sqlite_schema WHERE type='table' AND name='chat_v2_compaction_memory_flushes'",
            ) { it.long(0) }.single()
            assertEquals("rejecting the oversized turn must not even initialize the lazy memory-flush ledger", 0L, flushLedger)
        }
    }

    private suspend fun seedHistory(chat: SqlDatabase, sessionId: String) {
        val messages = (0 until 28).map { index ->
            val role = if (index % 2 == 0) "user" else "assistant"
            ChatMessage("msg_s325_$index", sessionId, role, listOf("blk_s325_$index"), index.toLong() + 1)
        }
        val blocks = messages.map { message ->
            ChatBlock(
                message.blockIds.single(),
                message.id,
                "content",
                "success",
                0,
                BlockDetails(content = "synthetic automation history " + " relay".repeat(170)),
            )
        }
        val at = "2026-12-03T00:00:00Z"
        SqlChatRepository(chat).save(ChatConversation(ChatSession(sessionId, "chat", at, at), messages, blocks))
    }
}
