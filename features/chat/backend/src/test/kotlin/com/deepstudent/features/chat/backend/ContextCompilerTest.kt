package com.deepstudent.features.chat.backend

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.features.chat.api.BlockDetails
import com.deepstudent.features.chat.api.BlockStorage
import com.deepstudent.features.chat.api.ChatBlock
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatMessage
import com.deepstudent.features.chat.api.ChatSession
import com.deepstudent.features.chat.api.MessagePayload
import com.deepstudent.features.chat.api.TurnSnapshot
import com.deepstudent.features.chat.backend.context.CompactionProjection
import com.deepstudent.features.chat.backend.context.CompilerInputs
import com.deepstudent.features.chat.backend.context.ContextBudget
import com.deepstudent.features.chat.backend.context.ContextCompiler
import com.deepstudent.features.chat.backend.context.ContextCompilerCompileOutcome
import com.deepstudent.features.chat.backend.context.ContextHistory
import com.deepstudent.features.chat.backend.context.ContextToolDefinition
import com.deepstudent.features.chat.backend.context.ContextTurn
import com.deepstudent.features.chat.backend.context.FrozenPrompt
import com.deepstudent.features.chat.backend.context.HistoryProjection
import com.deepstudent.features.chat.backend.context.InjectedContext.FormattedBlock
import com.deepstudent.features.chat.backend.context.MultimodalContentPart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompilerTest {
    private val oracle by lazy {
        val text = checkNotNull(javaClass.getResourceAsStream("/s312-context-oracle.json")).bufferedReader().use { it.readText() }
        JsonValue.parseObject(text)
    }

    @Test
    fun promptOrderEscapingAndStablePrefixMatchDesktop() = runTest {
        val fixture = field("prompt")
        val references = (fixture["refs"] as JsonValue.Array).values.map { FormattedBlock.Text((it as JsonValue.Text).value) }
        val input = defaults(fixture.string("query")).copy(
            prompt = FrozenPrompt(fixture.string("facts"), references, fixture.string("volatile"), "stable instructions"),
        )
        val result = ContextCompiler().compile(snapshot(), input)
        assertEquals(fixture.string("expected"), result.currentUserMessage.content)
        assertEquals("stable instructions", result.stableSystem)
        assertEquals(result, ContextCompiler().compile(snapshot(), input))
        val next = ContextCompiler().compile(snapshot(), input.copy(prompt = input.prompt.copy(turnVolatile = "next")))
        assertEquals(result.stableSystem, next.stableSystem)
    }

    @Test
    fun snapshotChronologyCurrentExclusionAndPersistedToolIdentity() = runTest {
        val user = row("u1", "user", "previous")
        val current = row("draft", "user", "exclude me")
        val assistant = row("a1", "assistant", "final answer")
        val tool = ChatBlock(
            "b-tool",
            "a1",
            "mcp_tool",
            "success",
            -1,
            BlockDetails(toolName = "lookup", toolInput = JsonValue.parse("""{"q":"错题"}"""), toolOutput = JsonValue.text("result")),
            storage = BlockStorage(toolCallId = "call-original", roundText = "tool round"),
        )
        val snap = snapshot(user, assistant, current, extra = listOf(tool))
        val result = ContextCompiler().compile(snap, defaults())
        assertEquals(listOf("previous", "tool round", "result", "final answer"), result.history.map { it.content })
        assertEquals(result.history[1].toolCall?.id, result.history[2].toolResult?.callId)
        assertEquals("call-original", result.history[1].toolCall?.id)
        assertEquals("draft", snap.conversation.messages.last().id)
    }

    @Test
    fun compactionProjectsExistingSummaryOrRestoresRawHistory() = runTest {
        val fixture = field("summary")
        val old = row("old", "user", "earlier")
        val tail = row("tail", "user", "latest")
        val summary = row("summary-artifact", "user", fixture.string("text"), type = "compaction_summary")
        val raw = snapshot(old, summary, tail)
        val record = CompactionProjection.CompactionRecord(fixture.string("id"), summary.message.id, null, tail.message.id, null)
        val input = defaults().copy(history = ContextHistory(compaction = record))
        val result = ContextCompiler().compile(raw, input)
        assertEquals(fixture.string("role"), result.history.first().role)
        assertEquals(fixture.string("expected"), result.history.first().content)
        assertEquals("latest", result.history.last().content)
        assertTrue(result.trims.summaryApplied)
        assertTrue("old" in result.trims.summarizedMessageIds)
        val fallback = ContextCompiler().compile(
            raw,
            input.copy(history = ContextHistory(compaction = record.copy(tailStartMessageId = "missing"))),
        )
        assertEquals(ContextCompilerCompileOutcome.RawHistoryFallback, fallback.outcome)
        assertEquals(listOf("earlier", "latest"), fallback.history.map { it.content })
    }

    @Test
    fun pinnedAndCurrentImagesWinAndDroppedBytesNeverEnterTheRequest() = runTest {
        val oldPinned = imageRow("image-0", pinned = true)
        val recent = imageRow("image-1", pinned = false)
        val snap = snapshot(oldPinned, recent)
        val input = defaults().copy(
            prompt = FrozenPrompt("facts", listOf(FormattedBlock.Image("image/jpeg", "fixture-2"))),
            budget = ContextBudget(imageBudget = 2, historyImageBudget = 1),
        )
        val result = ContextCompiler().compile(snap, input)
        assertEquals(3, result.diagnostics.imageSlotsTotal)
        assertEquals(2, result.diagnostics.imageSlotsSelected)
        assertEquals(listOf("ref-image-1"), result.trims.imageSources.map { it.imageId })
        assertTrue(result.history.all { it.attachments.imageBase64 == null })
        val pinned = result.history.first().attachments.multimodalContent.orEmpty().filterIsInstance<MultimodalContentPart.ImageUrl>()
        assertEquals(listOf("fixture-0"), pinned.map { it.base64 })
        val removed = result.history.last().attachments.multimodalContent.orEmpty()
        assertTrue(removed.none { it is MultimodalContentPart.ImageUrl })
        assertEquals(field("images").string("droppedNote"), (removed.last() as MultimodalContentPart.Text).text)
        val current = result.currentUserMessage.attachments.multimodalContent.orEmpty().filterIsInstance<MultimodalContentPart.ImageUrl>()
        assertEquals(listOf("fixture-2"), current.map { it.base64 })
        assertEquals(recent.message.payload, snap.conversation.messages.last().payload)
    }

    @Test
    fun oldToolsUseDesktopPlaceholderAndPreserveRecentAndSource() = runTest {
        val fixture = field("tool")
        val original = fixture.string("text")
        val user = row("u1", "user", "first")
        val assistants = (1..4).map { i -> toolRow("a$i", original) }
        val turns = listOf(user, assistants[0]) + (2..4).flatMap { i -> listOf(row("u$i", "user", "recent-$i"), assistants[i - 1]) }
        val snap = snapshot(*turns.toTypedArray())
        val result = ContextCompiler().compile(snap, defaults())
        val outputs = result.history.filter { it.toolResult != null }
        assertEquals(listOf(fixture.string("expected"), original, original, original), outputs.map { it.content })
        assertEquals("call-a1", result.trims.microcompactSources.single().callId)
        assertEquals(JsonValue.text(original), snap.conversation.blocks.first { it.messageId == "a1" }.details.toolOutput)
    }

    @Test
    fun protectedBudgetDoesNotSilentlyDropHistoryAndToolsAreOnlyDeclarations() = runTest {
        val tool = ContextToolDefinition("lookup", JsonValue.parseObject("""{"type":"object"}"""))
        val tools = mutableListOf(tool)
        val input = defaults().copy(budget = ContextBudget(tokenBudget = 1), history = ContextHistory(tools = tools))
        val result = ContextCompiler().compile(snapshot(row("old", "user", "earlier text")), input)
        tools.clear()
        assertEquals(ContextCompilerCompileOutcome.ContextWindowExceeded, result.outcome)
        assertEquals(listOf("earlier text"), result.history.map { it.content })
        assertEquals(listOf(tool), result.tools)
        assertThrows(UnsupportedOperationException::class.java) { (result.history as MutableList).clear() }
    }

    @Test
    fun imagesPreparedOutsideThePromptStillConsumeTheInputBudget() = runTest {
        val compiler = ContextCompiler(counters = { 0 })
        val input = defaults().copy(budget = ContextBudget(tokenBudget = 8_191), attachedImages = 1)
        val over = compiler.compile(snapshot(), input)
        assertEquals(8_192L, over.diagnostics.estimatedTokens)
        assertEquals(ContextCompilerCompileOutcome.ContextWindowExceeded, over.outcome)
        val atLimit = compiler.compile(snapshot(), input.copy(budget = ContextBudget(tokenBudget = 8_192)))
        assertEquals(ContextCompilerCompileOutcome.Ok, atLimit.outcome)
    }

    @Test
    fun cancellationWhileCountingPublishesNoResultAndDiagnosticsHaveNoText() = runTest {
        val entered = CompletableDeferred<Unit>()
        val records = mutableListOf<LogRecord>()
        val compiler = ContextCompiler(
            counters = {
                entered.complete(Unit)
                awaitCancellation()
            },
            logger = object : com.deepstudent.core.common.logging.Logger {
                override fun log(record: LogRecord) {
                    records += record
                }
            },
        )
        val source = snapshot(row("old", "user", "original private text"))
        val job = async { compiler.compile(source, defaults("private query")) }
        entered.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals("original private text", source.conversation.blocks.single().details.content)
        val diagnostic = records.single().fields?.literal().orEmpty()
        assertTrue(diagnostic.contains("cancelled"))
        assertFalse(diagnostic.contains("private"))
    }

    @Test
    fun malformedCanonicalArrayIsRejectedAsAWhole() {
        assertNull(HistoryProjection.decodeCanonicalContent(JsonValue.parse("""[{"type":"text","text":"ok"},{"type":"image_ref"}]""")))
    }

    private fun defaults(query: String = "current") = CompilerInputs(ContextTurn("s", query, "draft", "pending"), FrozenPrompt("facts"))

    private fun snapshot(vararg rows: Row, extra: List<ChatBlock> = emptyList()) = TurnSnapshot.freeze(
        ChatConversation(ChatSession("s", "chat", "a", "b"), rows.map { it.message }, rows.map { it.block } + extra),
    )

    private fun row(id: String, role: String, text: String, type: String = "content") = Row(
        ChatMessage(id, "s", role, listOf("b-$id"), 0),
        ChatBlock("b-$id", id, type, "success", 0, BlockDetails(content = text)),
    )

    private fun imageRow(id: String, pinned: Boolean): Row {
        val row = row(id, "user", id)
        val fixture = id.removePrefix("image-")
        val payload = MessagePayload(
            metadata = JsonValue.parseObject(
                """{"canonicalContent":[{"type":"image_ref","image_id":"ref-$id","mime_type":"image/jpeg","pinned":$pinned}]}""",
            ),
            attachments = JsonValue.parse("""[{"type":"image","previewUrl":"data:image/jpeg;base64,fixture-$fixture"}]"""),
        )
        return row.copy(message = row.message.copy(payload = payload))
    }

    private fun toolRow(id: String, output: String): Row = Row(
        ChatMessage(id, "s", "assistant", listOf("b-$id"), 0),
        ChatBlock(
            "b-$id",
            id,
            "mcp_tool",
            "success",
            0,
            BlockDetails(toolName = "lookup", toolOutput = JsonValue.text(output)),
            storage = BlockStorage(toolCallId = "call-$id"),
        ),
    )

    private fun field(name: String) = oracle[name] as JsonValue.Object
    private fun JsonValue.Object.string(key: String) = (get(key) as JsonValue.Text).value

    private data class Row(val message: ChatMessage, val block: ChatBlock)
}
