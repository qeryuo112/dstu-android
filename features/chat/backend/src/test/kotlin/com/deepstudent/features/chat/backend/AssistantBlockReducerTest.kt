package com.deepstudent.features.chat.backend

import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.features.chat.backend.application.AssistantAcceptance
import com.deepstudent.features.chat.backend.application.AssistantBlockKind
import com.deepstudent.features.chat.backend.application.AssistantBlockLimits
import com.deepstudent.features.chat.backend.application.AssistantBlockReducer
import com.deepstudent.features.chat.backend.application.AssistantRejection
import com.deepstudent.features.chat.backend.application.AssistantStreamEvent
import com.deepstudent.features.chat.backend.application.AssistantToolState
import com.deepstudent.features.chat.backend.application.AssistantTurnPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantBlockReducerTest {
    private val messageId = "msg_s310"
    private val generation = 7L

    private fun reducer(limits: AssistantBlockLimits = AssistantBlockLimits()) = AssistantBlockReducer(messageId, generation, limits)

    private fun text(value: String) = AssistantStreamEvent.Text(value)
    private fun reasoning(value: String) = AssistantStreamEvent.Reasoning(value)

    private fun tool(
        index: Int,
        id: String? = null,
        name: String? = null,
        fragment: String? = null,
        snapshot: String? = null,
        complete: Boolean = false,
    ) = AssistantStreamEvent.ToolDelta(index, id, name, fragment, snapshot, complete)

    private fun accept(reducer: AssistantBlockReducer, sequence: Long, event: AssistantStreamEvent) = reducer.accept(sequence, event)

    // ---------------------------------------------------------------- content deltas

    @Test
    fun adjacentContentFragmentsAppendEvenWhenTheyRepeat() {
        val reducer = reducer()
        accept(reducer, 0, text("ab"))
        accept(reducer, 1, text("ab"))
        accept(reducer, 2, text("ab"))

        val block = reducer.snapshot().blocks.single()
        assertEquals(AssistantBlockKind.CONTENT, block.kind)
        assertEquals("ababab", block.text)
        assertEquals(0, block.order)
        assertEquals(2L, block.position)
    }

    @Test
    fun splitFramesAndJoinedFrameProduceTheSameContent() {
        val split = reducer()
        listOf("Hel", "lo ", "wor", "ld").forEachIndexed { index, value -> accept(split, index.toLong(), text(value)) }
        val joined = reducer()
        accept(joined, 0, text("Hello world"))

        assertEquals(joined.snapshot().blocks.single().text, split.snapshot().blocks.single().text)
        assertEquals("Hello world", split.snapshot().blocks.single().text)
    }

    @Test
    fun reasoningAndContentAlternationOpensDistinctBlocks() {
        val reducer = reducer()
        accept(reducer, 0, reasoning("r1"))
        accept(reducer, 1, text("c1"))
        accept(reducer, 2, reasoning("r2"))
        accept(reducer, 3, text("c2"))
        accept(reducer, 4, AssistantStreamEvent.Completed)

        val blocks = reducer.snapshot().blocks
        assertEquals(
            listOf(
                AssistantBlockKind.THINKING to "r1",
                AssistantBlockKind.CONTENT to "c1",
                AssistantBlockKind.THINKING to "r2",
                AssistantBlockKind.CONTENT to "c2",
            ),
            blocks.map { it.kind to it.text },
        )
        assertEquals(listOf(0, 1, 2, 3), blocks.map { it.order })
        assertEquals(blocks.size, blocks.map { it.blockId }.toSet().size)
    }

    @Test
    fun sameContentBlocksKeepDifferentStableIds() {
        val first = reducer()
        accept(first, 0, text("same"))
        val second = reducer()
        accept(second, 0, text("same"))

        assertEquals(first.snapshot().blocks.single().blockId, second.snapshot().blocks.single().blockId)
    }

    @Test
    fun blockIdsAreScopedByGeneration() {
        val other = AssistantBlockReducer(messageId, generation + 1)
        accept(other, 0, text("x"))
        val current = reducer()
        accept(current, 0, text("x"))

        assertNotEquals(current.snapshot().blocks.single().blockId, other.snapshot().blocks.single().blockId)
    }

    @Test
    fun textBudgetRejectionLeavesContentAndCursorUntouched() {
        val reducer = reducer(AssistantBlockLimits(maxContentChars = 4))
        accept(reducer, 0, text("abcd"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TEXT_BUDGET),
            accept(reducer, 1, text("e")),
        )

        val snapshot = reducer.snapshot()
        assertEquals("abcd", snapshot.blocks.single().text)
        assertEquals(0L, snapshot.lastSequence)
    }

    @Test
    fun thinkingBudgetIsSeparateFromContentBudget() {
        val reducer = reducer(AssistantBlockLimits(maxThinkingChars = 2))
        accept(reducer, 0, reasoning("ab"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.THINKING_BUDGET),
            accept(reducer, 1, reasoning("c")),
        )
        accept(reducer, 2, text("content still allowed"))
        assertEquals(2, reducer.snapshot().blocks.size)
    }

    @Test
    fun blockBudgetRejectsASwitchInsteadOfDroppingText() {
        val reducer = reducer(AssistantBlockLimits(maxBlocks = 1))
        accept(reducer, 0, text("a"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.BLOCK_BUDGET),
            accept(reducer, 1, reasoning("r")),
        )
        assertEquals(1, reducer.snapshot().blocks.size)
    }

    @Test
    fun contentBudgetSpansBlocksInsteadOfApplyingPerBlock() {
        val reducer = reducer(AssistantBlockLimits(maxContentChars = 4))
        accept(reducer, 0, text("abc"))
        accept(reducer, 1, reasoning("think"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TEXT_BUDGET),
            accept(reducer, 2, text("def")),
        )
        assertEquals(listOf("abc", "think"), reducer.snapshot().blocks.map { it.text })
    }

    @Test
    fun toolRowsShareTheBlockBudget() {
        val reducer = reducer(AssistantBlockLimits(maxBlocks = 1))
        accept(reducer, 0, text("a"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.BLOCK_BUDGET),
            accept(reducer, 1, tool(0, name = "lookup", fragment = "{}")),
        )
        assertEquals(1, reducer.snapshot().blocks.size)
    }

    // ---------------------------------------------------------------- sequence identity

    @Test
    fun equalSequenceWithSameFrameIsADuplicate() {
        val reducer = reducer()
        accept(reducer, 5, text("once"))
        assertEquals(AssistantAcceptance.Duplicate(5), accept(reducer, 5, text("once")))
        assertEquals("once", reducer.snapshot().blocks.single().text)
    }

    @Test
    fun equalSequenceWithDifferentFrameIsAConflictAndChangesNothing() {
        val reducer = reducer()
        accept(reducer, 5, text("first"))
        assertEquals(AssistantAcceptance.Conflict(5, 5), accept(reducer, 5, text("second")))

        val snapshot = reducer.snapshot()
        assertEquals("first", snapshot.blocks.single().text)
        assertEquals(5L, snapshot.lastSequence)
    }

    @Test
    fun repeatedIdenticalDeltasAtDistinctSequencesAreBothKept() {
        val reducer = reducer()
        accept(reducer, 0, text("same"))
        accept(reducer, 1, text("same"))
        assertEquals("samesame", reducer.snapshot().blocks.single().text)
    }

    @Test
    fun lowerSequenceIsStale() {
        val reducer = reducer()
        accept(reducer, 3, text("a"))
        assertEquals(AssistantAcceptance.Stale(2, 3), accept(reducer, 2, text("b")))
        assertEquals("a", reducer.snapshot().blocks.single().text)
    }

    @Test
    fun negativeSequenceIsRejected() {
        val reducer = reducer()
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.INVALID_SEQUENCE),
            accept(reducer, -1, text("a")),
        )
        assertEquals(-1L, reducer.snapshot().lastSequence)
    }

    @Test
    fun gapsAreCountedButNeverWaitedFor() {
        val reducer = reducer()
        accept(reducer, 0, text("a"))
        accept(reducer, 3, text("b"))
        accept(reducer, 7, text("c"))

        val snapshot = reducer.snapshot()
        assertEquals("abc", snapshot.blocks.single().text)
        assertEquals(7L, snapshot.lastSequence)
        // Sequences 1,2 and 4,5,6 were never accepted: five gaps in total.
        assertEquals(5L, snapshot.skippedSequences)
    }

    // ---------------------------------------------------------------- tools

    @Test
    fun toolFragmentArrivesBeforeIdentityThenIsAssembledOnCompletion() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, fragment = "{\"note\":"))
        accept(reducer, 1, tool(0, id = "call_1", name = "note_read", fragment = "\"n1\"}"))
        assertEquals(AssistantToolState.PENDING, reducer.snapshot().blocks.single().tool!!.state)
        assertNull(reducer.snapshot().blocks.single().tool!!.arguments)

        accept(reducer, 2, AssistantStreamEvent.Completed)
        val assembled = reducer.snapshot().blocks.single().tool!!
        assertEquals(AssistantToolState.ASSEMBLED, assembled.state)
        assertEquals("{\"note\":\"n1\"}", assembled.arguments)
        assertEquals("call_1", assembled.toolCallId)
        assertEquals("note_read", assembled.toolName)
    }

    @Test
    fun multipleToolIndicesDoNotOverwriteEachOther() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, id = "a", name = "first", fragment = "{\"x\":1}"))
        accept(reducer, 1, tool(1, id = "b", name = "second", fragment = "{\"y\":2}"))
        accept(reducer, 2, tool(0, fragment = ""))
        accept(reducer, 3, AssistantStreamEvent.Completed)

        val tools = reducer.snapshot().blocks.mapNotNull { it.tool }
        assertEquals(listOf(0, 1), tools.map { it.index })
        assertEquals(listOf("first", "second"), tools.map { it.toolName })
        assertEquals(listOf("{\"x\":1}", "{\"y\":2}"), tools.map { it.arguments })
    }

    @Test
    fun explicitSnapshotReplacesAccumulatedFragments() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, id = "a", name = "f", fragment = "{\"partial\":"))
        accept(reducer, 1, tool(0, fragment = "1}"))
        accept(reducer, 2, tool(0, snapshot = "{\"final\":true}", complete = true))

        val value = reducer.snapshot().blocks.single().tool!!
        assertEquals(AssistantToolState.ASSEMBLED, value.state)
        assertEquals("{\"final\":true}", value.arguments)
    }

    @Test
    fun geminiRevisionSnapshotOverwritesTheSameAssembledCall() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, id = "fc-native-1", name = "lookup", snapshot = "{\"first\":1}", complete = true))
        assertEquals(AssistantToolState.ASSEMBLED, reducer.snapshot().blocks.single().tool!!.state)

        // Frozen google-images-tools resends the same id/name on every full snapshot.
        val revision = accept(
            reducer,
            1,
            tool(0, id = "fc-native-1", name = "lookup", snapshot = "{\"first\":1,\"retried\":true}", complete = true),
        )
        assertTrue(revision is AssistantAcceptance.Applied)
        assertTrue((revision as AssistantAcceptance.Applied).changed)
        assertEquals("{\"first\":1,\"retried\":true}", reducer.snapshot().blocks.single().tool!!.arguments)
        assertEquals("fc-native-1", reducer.snapshot().blocks.single().tool!!.toolCallId)
    }

    @Test
    fun identicalRevisionSnapshotIsANoOp() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, id = "fc-native-1", name = "lookup", snapshot = "{\"first\":1}", complete = true))
        val repeat = accept(reducer, 1, tool(0, id = "fc-native-1", name = "lookup", snapshot = "{\"first\":1}", complete = true))

        assertEquals(AssistantAcceptance.Applied(1, changed = false), repeat)
        assertEquals("{\"first\":1}", reducer.snapshot().blocks.single().tool!!.arguments)
    }

    @Test
    fun fragmentAfterExplicitCompletionIsRejected() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, name = "lookup", snapshot = "{\"a\":1}", complete = true))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TOOL_ALREADY_ASSEMBLED),
            accept(reducer, 1, tool(0, fragment = "{\"b\":2}")),
        )
        assertEquals("{\"a\":1}", reducer.snapshot().blocks.single().tool!!.arguments)
    }

    @Test
    fun invalidJsonAtCompletionIsWithheldWithoutArguments() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, name = "lookup", fragment = "{\"a\":"))
        accept(reducer, 1, tool(0, complete = true))

        val value = reducer.snapshot().blocks.single().tool!!
        assertEquals(AssistantToolState.WITHHELD, value.state)
        assertNull(value.arguments)
    }

    @Test
    fun nonObjectJsonIsWithheld() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, name = "lookup", snapshot = "[1,2]", complete = true))
        assertEquals(AssistantToolState.WITHHELD, reducer.snapshot().blocks.single().tool!!.state)
        assertNull(reducer.snapshot().blocks.single().tool!!.arguments)
    }

    @Test
    fun missingToolNameIsWithheld() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, id = "call_1", snapshot = "{}", complete = true))
        assertEquals(AssistantToolState.WITHHELD, reducer.snapshot().blocks.single().tool!!.state)
    }

    @Test
    fun identityConflictIsRejectedAndKeepsTheOriginalCall() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, id = "call_a", name = "first", fragment = "{}"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TOOL_IDENTITY_CONFLICT),
            accept(reducer, 1, tool(0, id = "call_b", fragment = "1")),
        )
        val value = reducer.snapshot().blocks.single().tool!!
        assertEquals("call_a", value.toolCallId)
        assertEquals("first", value.toolName)
    }

    @Test
    fun failedTurnKeepsTextButWithholdsEveryToolArgument() {
        val reducer = reducer()
        accept(reducer, 0, text("partial answer"))
        accept(reducer, 1, tool(0, name = "lookup", snapshot = "{\"a\":1}", complete = true))
        accept(reducer, 2, AssistantStreamEvent.Failed("upstream"))

        val blocks = reducer.snapshot().blocks
        assertEquals("partial answer", blocks.first().text)
        assertEquals(AssistantToolState.WITHHELD, blocks.last().tool!!.state)
        assertNull(blocks.last().tool!!.arguments)
    }

    @Test
    fun cancelledTurnWithholdsPendingToolArguments() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, name = "lookup", fragment = "{\"a\":1}"))
        accept(reducer, 1, AssistantStreamEvent.Cancelled)

        assertEquals(AssistantTurnPhase.CANCELLED, reducer.snapshot().phase)
        assertNull(reducer.snapshot().blocks.single().tool!!.arguments)
    }

    @Test
    fun pendingToolWithoutExplicitCompletionIsAssembledAtTurnCompletion() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, id = "call_1", name = "lookup", fragment = "{\"a\":1}"))
        accept(reducer, 1, AssistantStreamEvent.Completed)

        val value = reducer.snapshot().blocks.single().tool!!
        assertEquals(AssistantToolState.ASSEMBLED, value.state)
        assertEquals("{\"a\":1}", value.arguments)
    }

    @Test
    fun completeFalseDoesNotSettleAnInvalidSlice() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, name = "lookup", snapshot = "{\"a\"", complete = false))
        assertEquals(AssistantToolState.PENDING, reducer.snapshot().blocks.single().tool!!.state)
    }

    @Test
    fun argumentsBudgetRejectionLeavesTheSlotPending() {
        val reducer = reducer(AssistantBlockLimits(maxToolArgumentBytes = 8))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TOOL_ARGUMENT_BUDGET),
            accept(reducer, 0, tool(0, name = "lookup", fragment = "0123456789")),
        )
        assertTrue(reducer.snapshot().blocks.isEmpty())
        assertEquals(-1L, reducer.snapshot().lastSequence)
    }

    @Test
    fun toolBudgetRejectsAdditionalIndices() {
        val reducer = reducer(AssistantBlockLimits(maxTools = 1))
        accept(reducer, 0, tool(0, name = "a", fragment = "{}"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TOOL_BUDGET),
            accept(reducer, 1, tool(1, name = "b", fragment = "{}")),
        )
        assertEquals(1, reducer.snapshot().blocks.size)
    }

    @Test
    fun negativeToolIndexAndEmptyDeltaAreRejected() {
        val reducer = reducer()
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.INVALID_TOOL_INDEX),
            accept(reducer, 0, tool(-1, name = "a", fragment = "{}")),
        )
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.INVALID_TOOL_DELTA),
            accept(reducer, 1, tool(0)),
        )
    }

    @Test
    fun toolArgumentsAreAbsentWhileWithheldEvenWhenTextWasCollected() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, name = "lookup", fragment = "{\"a\":1}"))
        accept(reducer, 1, AssistantStreamEvent.Failed("boom"))

        val block = reducer.snapshot().blocks.single()
        assertEquals(AssistantBlockKind.TOOL, block.kind)
        assertEquals("", block.text)
        assertNull(block.tool!!.arguments)
    }

    // ---------------------------------------------------------------- terminal behaviour

    @Test
    fun eventsAfterTerminalDoNotProduceContent() {
        val reducer = reducer()
        accept(reducer, 0, text("done"))
        accept(reducer, 1, AssistantStreamEvent.Completed)
        assertEquals(AssistantAcceptance.Applied(2, changed = false), accept(reducer, 2, text("late")))
        assertEquals("done", reducer.snapshot().blocks.single().text)
    }

    @Test
    fun secondTerminalEventIsANoOp() {
        val reducer = reducer()
        accept(reducer, 0, AssistantStreamEvent.Completed)
        assertEquals(AssistantAcceptance.Applied(1, changed = false), accept(reducer, 1, AssistantStreamEvent.Cancelled))
        assertEquals(AssistantTurnPhase.COMPLETED, reducer.snapshot().phase)
    }

    @Test
    fun contentAfterExplicitCompletionIsIgnored() {
        val reducer = reducer()
        accept(reducer, 0, text("answer"))
        accept(reducer, 1, AssistantStreamEvent.Completed)
        assertEquals(AssistantAcceptance.Applied(2, changed = false), accept(reducer, 2, text(" more")))
        assertEquals("answer", reducer.snapshot().blocks.single().text)
    }

    // ---------------------------------------------------------------- replay and redaction

    @Test
    fun replayingTheSameEventSequenceReproducesTheSameSnapshot() {
        val events = listOf(
            0L to reasoning("think"),
            1L to text("a"),
            2L to tool(0, id = "call_1", name = "lookup", fragment = "{\"q\":"),
            3L to text("b"),
            4L to tool(0, fragment = "\"x\"}"),
            5L to AssistantStreamEvent.Completed,
        )
        fun run(): String {
            val reducer = reducer()
            events.forEach { (sequence, event) -> accept(reducer, sequence, event) }
            return reducer.snapshot().toString()
        }

        assertEquals(run(), run())
        val reducer = reducer()
        events.forEach { (sequence, event) -> accept(reducer, sequence, event) }
        val snapshot = reducer.snapshot()
        // A tool block ends the continuous content segment, so the later "b" is its own block.
        assertEquals(
            listOf(AssistantBlockKind.THINKING, AssistantBlockKind.CONTENT, AssistantBlockKind.TOOL, AssistantBlockKind.CONTENT),
            snapshot.blocks.map { it.kind },
        )
        assertEquals(listOf("think", "a", "", "b"), snapshot.blocks.map { it.text })
        assertEquals(listOf(0, 1, 2, 3), snapshot.blocks.map { it.order })
        assertEquals("{\"q\":\"x\"}", snapshot.blocks[2].tool!!.arguments)
        assertEquals(AssistantTurnPhase.COMPLETED, snapshot.phase)
        assertEquals(5L, snapshot.lastSequence)
    }

    @Test
    fun snapshotsAndEventsNeverExposeTextInToString() {
        val reducer = reducer()
        accept(reducer, 0, text("secret answer"))
        accept(reducer, 1, tool(0, name = "lookup", fragment = "{\"secret\":1}", complete = true))
        accept(reducer, 2, AssistantStreamEvent.Completed)

        val dump = reducer.snapshot().toString() + reducer.snapshot().blocks.joinToString()
        assertFalse(dump.contains("secret"))
        assertFalse(text("secret answer").toString().contains("secret"))
        assertFalse(tool(0, name = "lookup", fragment = "{\"secret\":1}").toString().contains("secret"))
    }

    @Test
    fun diagnosticLogsCarryCountersOnlyAndSurviveAFailingLogger() {
        val records = mutableListOf<LogRecord>()
        val logger = object : Logger {
            override fun log(record: LogRecord) {
                records += record
                throw IllegalStateException("sink failure must not break the reducer")
            }
        }
        val reducer = AssistantBlockReducer(messageId, generation, logger = logger)
        accept(reducer, 0, text("secret answer"))
        accept(reducer, 1, AssistantStreamEvent.Completed)

        assertTrue(records.isNotEmpty())
        assertTrue(records.all { !it.fields.literal().contains("secret") })
        assertEquals("secret answer", reducer.snapshot().blocks.single().text)
    }

    @Test
    fun jsonInvalidToolArgumentsStayInternal() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, name = "lookup", snapshot = "not json", complete = true))
        assertEquals(AssistantToolState.WITHHELD, reducer.snapshot().blocks.single().tool!!.state)
        assertNull(reducer.snapshot().blocks.single().tool!!.arguments)
    }

    @Test
    fun otherGenerationFingerprintCannotSatisfyDuplicateAtSameSequence() {
        val first = AssistantBlockReducer(messageId, generation)
        accept(first, 0, text("a"))
        assertEquals(AssistantAcceptance.Duplicate(0), accept(first, 0, text("a")))
        assertEquals(AssistantAcceptance.Conflict(0, 0), accept(first, 0, AssistantStreamEvent.Completed))

        val second = AssistantBlockReducer(messageId, generation + 1)
        accept(second, 0, text("b"))
        assertEquals(AssistantAcceptance.Duplicate(0), accept(second, 0, text("b")))
        assertNotEquals(
            first.snapshot().blocks.single().blockId,
            second.snapshot().blocks.single().blockId,
        )
    }

    @Test
    fun withheldToolStillRejectsRevisionWhileStreaming() {
        val reducer = reducer()
        accept(reducer, 0, tool(0, name = "lookup", snapshot = "not json", complete = true))
        assertEquals(AssistantToolState.WITHHELD, reducer.snapshot().blocks.single().tool!!.state)
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TOOL_WITHHELD),
            accept(reducer, 1, tool(0, name = "lookup", snapshot = "{\"a\":1}", complete = true)),
        )
    }

    @Test
    fun everyTextBlockKeepsStableFirstAppearanceOrderAcrossTools() {
        val reducer = reducer()
        accept(reducer, 0, text("a"))
        accept(reducer, 1, tool(0, id = "call_1", name = "lookup", fragment = "{}"))
        accept(reducer, 2, text("b"))

        val orders = reducer.snapshot().blocks.map { it.blockId to it.order }
        assertEquals(listOf(0, 1, 2), orders.map { it.second })
        assertEquals(3, orders.map { it.first }.toSet().size)
    }

    @Test
    fun turnTotalArgumentBudgetSpansEveryCall() {
        val reducer = reducer(AssistantBlockLimits(maxToolArgumentBytes = 8, maxToolArgumentBytesTotal = 10))
        accept(reducer, 0, tool(0, id = "a", name = "first", fragment = "{\"a\":1}"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TOOL_ARGUMENT_BUDGET),
            accept(reducer, 1, tool(1, id = "b", name = "second", fragment = "{\"b\":1}")),
        )
        assertNull(reducer.snapshot().blocks.getOrNull(1)?.tool)
    }

    @Test
    fun rejectedPayloadLeavesToolStatePositionAndArgumentsUntouched() {
        val reducer = reducer(AssistantBlockLimits(maxToolArgumentBytes = 8, maxToolArgumentBytesTotal = 8))
        accept(reducer, 0, tool(0, name = "lookup", fragment = "{\"a\":1}"))
        assertEquals(
            AssistantAcceptance.Rejected(AssistantRejection.TOOL_ARGUMENT_BUDGET),
            accept(reducer, 1, tool(0, fragment = "\"xxxxxxxx\"")),
        )
        val block = reducer.snapshot().blocks.single()
        assertEquals(0L, block.position)
        assertEquals(AssistantToolState.PENDING, block.tool!!.state)
        accept(reducer, 2, AssistantStreamEvent.Completed)
        assertEquals("{\"a\":1}", reducer.snapshot().blocks.single().tool!!.arguments)
    }

    @Test
    fun toolBlockPositionTracksTheLastAcceptedToolDelta() {
        val reducer = reducer()
        accept(reducer, 0, text("a"))
        accept(reducer, 5, tool(0, id = "call_1", name = "lookup", fragment = "{}"))
        accept(reducer, 9, AssistantStreamEvent.Completed)

        val toolBlock = reducer.snapshot().blocks.last { it.kind == AssistantBlockKind.TOOL }
        assertEquals(9L, toolBlock.position)
        assertEquals(5L, toolBlock.firstSequence)
    }

    @Test
    fun withheldToolReleasesItsArgumentBudget() {
        val reducer = reducer(AssistantBlockLimits(maxToolArgumentBytes = 8, maxToolArgumentBytesTotal = 8))
        accept(reducer, 0, tool(0, name = "broken", fragment = "{\"aaaa\"", complete = true))
        assertEquals(AssistantToolState.WITHHELD, reducer.snapshot().blocks.single().tool!!.state)
        accept(reducer, 1, tool(1, name = "other", fragment = "{\"b\":1}", complete = true))
        assertEquals(2, reducer.snapshot().blocks.size)
        assertEquals(AssistantToolState.ASSEMBLED, reducer.snapshot().blocks.last().tool!!.state)
        assertEquals("{\"b\":1}", reducer.snapshot().blocks.last().tool!!.arguments)
    }
}
