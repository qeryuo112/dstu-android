package com.deepstudent.features.chat.data

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatBudgetConsumption
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationReadback
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTokenPricing
import com.deepstudent.features.chat.api.ChatTreeLimits
import com.deepstudent.features.chat.api.ChatTurnBlock
import com.deepstudent.features.chat.api.ChatTurnBlockKind
import com.deepstudent.features.chat.api.ChatTurnUsage
import com.deepstudent.features.chat.api.ChatTurnUsageMetadata
import com.deepstudent.features.chat.api.readUnsigned
import com.deepstudent.features.chat.backend.application.ChatGenerationPlan
import com.deepstudent.features.chat.backend.application.ChatGenerationPlanner
import com.deepstudent.features.chat.backend.application.ChatGenerationToolBlock
import com.deepstudent.features.chat.backend.application.ChatRunBudgetPolicy
import com.deepstudent.features.chat.backend.application.ChatSubagentAllowanceRequest
import com.deepstudent.features.chat.backend.application.ChatVariantOutcome
import com.deepstudent.features.chat.backend.application.ChatVariantPhase
import com.deepstudent.platform.database.DatabaseDiagnostic
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

class S318SqlChatRoundsTest {
    private val root = Files.createTempDirectory("s318-sql-rounds-").toFile()
    private val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "config/schema/final-lock.json").isFile }
    private val migrations = MigrationSource { project.resolve(it).readBytes() }
    private val now = Instant.parse("2026-11-30T04:00:00Z")
    private val task = TaskId.parse("task_s318_sql_rounds")
    private val session = "sess_s318_sql_rounds"
    private val budget = ChatRunBudget(session, pricing = ChatTokenPricing(1_000_000, 1_000_000))
    private val tools = listOf(
        ChatGenerationToolBlock("blk_tool_a", "call-A", "test_add", jsonObject("""{"a":1,"b":2}"""), jsonObject("""{"sum":3}"""), null),
        ChatGenerationToolBlock("blk_tool_b", "call-B", "test_add", jsonObject("""{"a":5,"b":6}"""), jsonObject("""{"sum":11}"""), null),
    )

    @After fun cleanup() {
        root.deleteRecursively()
    }

    @Test fun orderedToolBatchAndVisibleRoundsSurviveReopen() = runBlocking {
        val failure = ChatGenerationToolBlock(
            "blk_bad",
            "call-invalid",
            "test_add",
            null,
            jsonObject("""{"error":"ARGUMENTS_INVALID"}"""),
            "ARGUMENTS_INVALID",
        )
        val batch = tools + failure
        val plan = open().use { db ->
            val store = store(db)
            val plan = begin(store, null, null)
            val (first, sibling) = plan.slots
            store.append(plan, first, listOf(block("blk_before", "bef")), now)
            store.append(plan, first, listOf(block("blk_before", "before")), now)
            store.publishToolBatch(plan, first, batch, now)
            store.append(plan, first, listOf(block("blk_after", "after")), now)
            store.append(plan, sibling, listOf(block("blk_sibling", "sibling")), now)
            store.settle(plan, first, ChatVariantOutcome(ChatVariantPhase.SUCCESS), now)
            store.settle(plan, sibling, ChatVariantOutcome(ChatVariantPhase.SUCCESS), now)
            store.complete(plan, now)
            assertOrderedRows(store, plan, batch)
            plan
        }
        open().use { db -> assertOrderedRows(store(db), plan, batch) }
    }

    @Test fun failedPublicationRollsBackAndCancelledSlotCannotWrite() = runBlocking {
        open().use { db ->
            val store = store(db)
            val plan = begin(store, budget, null)
            val (first, sibling) = plan.slots
            store.append(plan, first, listOf(block("blk_before", "before")), now)
            val before = checkNotNull(store.readback(task, 1))
            db.execute(
                """CREATE TRIGGER s318_test_fail_second BEFORE INSERT ON chat_v2_blocks
                   WHEN NEW.id='blk_tool_b' AND EXISTS (SELECT 1 FROM chat_v2_blocks WHERE id='blk_tool_a')
                   BEGIN
                       INSERT INTO chat_v2_blocks(id,message_id,block_type) VALUES('blk_before',NEW.message_id,'content');
                   END""",
            )
            val rejected = runCatching { store.publishToolBatch(plan, first, tools, now) }.exceptionOrNull()
            assertEquals("expected the second SQLite insert to fail", DatabaseDiagnostic.CONSTRAINT_FAILED.fixedMessage, rejected?.message)
            val rolledBack = checkNotNull(store.readback(task, 1))
            assertEquals(before.blocks, rolledBack.blocks)
            assertEquals(before.assistant.blockIds, rolledBack.assistant.blockIds)
            assertEquals(before.assistant.variantItems(), rolledBack.assistant.variantItems())
            db.execute("DROP TRIGGER s318_test_fail_second")

            store.settle(plan, first, ChatVariantOutcome(ChatVariantPhase.CANCELLED), now)
            val cancelled = checkNotNull(store.readback(task, 1))
            val ledger = budgetState(db)
            assertNotStreaming { store.reserveContinuation(plan, first, usage(1, 1), now) }
            assertNotStreaming { store.reserveToolBatch(plan, first, 1, now) }
            assertNotStreaming { store.publishToolBatch(plan, first, tools.take(1), now) }
            val after = checkNotNull(store.readback(task, 1))
            assertEquals(cancelled.blocks, after.blocks)
            assertEquals(cancelled.assistant, after.assistant)
            assertEquals(ledger, budgetState(db))
            val variants = checkNotNull(after.assistant.variantItems()).associateBy { it.id }
            assertEquals("cancelled", variants.getValue(first.id).status)
            assertEquals("streaming", variants.getValue(sibling.id).status)
            assertEquals(emptyList<String>(), variants.getValue(sibling.id).blockIds)
        }
    }

    @Test fun continuationReservesRoundButSettlesUsageOnlyOnce() = runBlocking {
        val (plan, reserved) = open().use { db ->
            val store = store(db)
            val plan = begin(store, budget)
            val slot = plan.slots.single()
            val start = budgetState(db)
            assertEquals(ChatBudgetConsumption(rounds = 1), start.spent)
            val owner = checkNotNull(db.readGeneration(task, 1)).budgetAttempt(slot.id)
            assertEquals(owner.taskId.value to owner.generation, start.owner)

            store.reserveContinuation(plan, slot, usage(6, 2), now.plusSeconds(1))
            val next = budgetState(db)
            assertEquals(ChatBudgetConsumption(rounds = 2), next.spent)
            assertEquals(0uL, next.tree.readUnsigned("tokensIn"))
            assertEquals(0uL, next.tree.readUnsigned("tokensOut"))
            assertEquals(1uL, next.tree.readUnsigned("wallClockSecs"))
            assertEquals(start.owner, next.owner)
            assertEquals(start.pricing, next.pricing)
            assertEquals(start.limits, next.limits)
            assertEquals(start.localLimits, next.localLimits)
            plan to next
        }
        open().use { db ->
            val store = store(db)
            assertEquals(reserved, budgetState(db))
            val slot = plan.slots.single()
            val final = ChatVariantOutcome(ChatVariantPhase.SUCCESS, usage(16, 5))
            repeat(2) { store.settle(plan, slot, final, now.plusSeconds(2)) }
            val done = budgetState(db)
            assertEquals(ChatBudgetConsumption(rounds = 2, costMicrosUsd = 21), done.spent)
            assertEquals(16uL, done.tree.readUnsigned("tokensIn"))
            assertEquals(5uL, done.tree.readUnsigned("tokensOut"))
            assertNull(done.owner)
            val outbox = db.query(
                "SELECT variant_id,prompt_tokens,completion_tokens,total_tokens FROM __android_chat_variant_usage WHERE task_id=? AND generation=?",
                listOf(text(task.value), integer(1)),
            ) { listOf(it.text(0), it.long(1), it.long(2), it.long(3)) }
            assertEquals(listOf(listOf(slot.id, 16L, 5L, 21L)), outbox)
        }
    }

    @Test fun projectedRoundTokenCostAndTimeLimitsRejectWithoutChangingCounters() = runBlocking {
        val cases = listOf(
            "ROUNDS" to budget.copy(maxRounds = 1),
            "TOKENS" to budget.copy(treeLimits = ChatTreeLimits(maxTokens = 8uL)),
            "COST" to budget.copy(maxCostMicrosUsd = 8),
            "TIME" to budget.copy(treeLimits = ChatTreeLimits(maxWallClockSecs = 1uL)),
        )
        for ((cause, limits) in cases) {
            open(cause).use { db ->
                val store = store(db)
                val plan = begin(store, limits)
                val before = budgetState(db)
                assertNotNull(before.owner)
                val at = if (cause == "TIME") now.plusSeconds(2) else now
                assertBudgetError(cause) { store.reserveContinuation(plan, plan.slots.single(), usage(6, 2), at) }
                assertEquals("$cause changed stored counters or ownership", before, budgetState(db))
            }
        }
        open("missing").use { db ->
            val store = store(db)
            val plan = begin(store, budget)
            val before = budgetState(db)
            for (observed in listOf(null, usage(6, 2).copy(completionTokens = null, totalTokens = null))) {
                val missing = runCatching { store.reserveContinuation(plan, plan.slots.single(), observed, now) }.exceptionOrNull()
                assertTrue("missing measurable usage must deny continuation", missing is DstuException)
                assertEquals(before, budgetState(db))
            }
        }
    }

    @Test fun wholeToolBatchUsesFrozenRemainingCountAndTime() = runBlocking {
        val limits = budget.copy(maxRounds = 1, treeLimits = ChatTreeLimits(maxToolCalls = 1uL, maxWallClockSecs = 1uL))
        val (plan, reserved) = open().use { db ->
            val store = store(db)
            val plan = begin(store, limits)
            val slot = plan.slots.single()
            val before = budgetState(db)
            assertEquals(1L, before.spent.rounds)
            assertEquals(0uL, before.tree.readUnsigned("toolCalls"))
            assertToolCountDenied { store.reserveToolBatch(plan, slot, 2, now) }
            assertEquals(before, budgetState(db))
            store.reserveToolBatch(plan, slot, 1, now)
            val after = budgetState(db)
            assertEquals(before.tree.withToolCalls(1), after.tree)
            assertEquals(before.copy(tree = after.tree), after)
            plan to after
        }
        open().use { db ->
            val store = store(db)
            assertEquals(reserved, budgetState(db))
            val slot = plan.slots.single()
            assertToolCountDenied { store.reserveToolBatch(plan, slot, 1, now) }
            assertEquals(reserved, budgetState(db))
            assertBudgetError("TIME") { store.reserveToolBatch(plan, slot, 1, now.plusSeconds(2)) }
            assertEquals(reserved, budgetState(db))
        }
    }

    @Test fun ptcAllowanceChargesTheLiveParentWithoutAddingToolBlocks() = runBlocking {
        val limits = budget.copy(treeLimits = ChatTreeLimits(maxToolCalls = 3uL, maxWallClockSecs = 3uL))
        val at = now.plusSeconds(1).plusNanos(234_567_891)
        val (plan, reserved, visible) = open().use { db ->
            val store = store(db)
            val plan = begin(store, limits)
            val slot = plan.slots.single()
            store.reserveToolBatch(plan, slot, 1, now)
            store.publishToolBatch(plan, slot, tools.take(1), now)
            val topLevel = budgetState(db)
            val visible = checkNotNull(store.readback(task, 1))
            val owner = checkNotNull(db.readGeneration(task, 1)).budgetAttempt(slot.id)
            assertEquals(owner.taskId.value to owner.generation, topLevel.owner)
            assertEquals(1uL, topLevel.tree.readUnsigned("toolCalls"))
            assertEquals(ChatBudgetConsumption(rounds = 1), topLevel.spent)
            assertEquals(listOf(tools.first().id), visible.blocks.filter { it.type == "mcp_tool" }.map { it.id })

            val granted = store.reservePtcAllowance(plan, slot, 2, 120_000, at)
            val remaining = Duration.between(at, now.plusSeconds(3)).toMillis()
            assertTrue("PTC wall grant $granted ms exceeds the real remaining $remaining ms or is not positive", granted in 1..remaining)
            val expectedTree = JsonValue.Object.from(topLevel.tree.withToolCalls(3).asMap() + ("wallClockSecs" to JsonValue.integer(1)))
            val reserved = budgetState(db)
            assertEquals(topLevel.copy(tree = expectedTree, updatedAt = at.toString()), reserved)
            assertPtcVisibleUnchanged(store, visible)
            println("ptc allowance wallMs=$granted/$remaining toolCalls=1->3 wallClockSecs=0->1 rounds=1->1 mcp_tool=1->1")
            Triple(plan, reserved, visible)
        }
        open().use { db ->
            val store = store(db)
            assertEquals(reserved, budgetState(db))
            assertPtcVisibleUnchanged(store, visible)
            assertBudgetError("TOOL_CALLS") { store.reservePtcAllowance(plan, plan.slots.single(), 1, 120_000, at) }
            assertEquals(reserved, budgetState(db))
            assertPtcVisibleUnchanged(store, visible)
        }
    }

    @Test fun ptcAllowanceRejectsBeforeChangingAnyBudgetWhenFenced() = runBlocking {
        open("ptc-quota").use { db ->
            val store = store(db)
            val plan = begin(store, budget.copy(treeLimits = ChatTreeLimits(maxToolCalls = 1uL)))
            val slot = plan.slots.single()
            store.reserveToolBatch(plan, slot, 1, now)
            assertPtcRejectionUnchanged(db, store) {
                assertBudgetError("TOOL_CALLS") { store.reservePtcAllowance(plan, slot, 1, 120_000, now) }
            }
        }
        open("ptc-time").use { db ->
            val store = store(db)
            val plan = begin(store, budget.copy(treeLimits = ChatTreeLimits(maxToolCalls = 3uL, maxWallClockSecs = 3uL)))
            val slot = plan.slots.single()
            for (at in listOf(now.plusSeconds(3), now.plusSeconds(4))) {
                assertPtcRejectionUnchanged(db, store) {
                    assertBudgetError("TIME") { store.reservePtcAllowance(plan, slot, 1, 120_000, at) }
                }
            }
            store.settle(plan, slot, ChatVariantOutcome(ChatVariantPhase.CANCELLED), now)
            assertPtcRejectionUnchanged(db, store) {
                assertNotStreaming { store.reservePtcAllowance(plan, slot, 1, 120_000, now) }
            }
        }
        open("ptc-no-budget").use { db ->
            val store = store(db)
            val plan = begin(store, null)
            val visible = checkNotNull(store.readback(task, 1))
            assertEquals(0L to 0L, ptcBudgetRowCounts(db))
            assertBudgetError("REQUIRED") { store.reservePtcAllowance(plan, plan.slots.single(), 1, 120_000, now) }
            assertEquals(0L to 0L, ptcBudgetRowCounts(db))
            assertPtcVisibleUnchanged(store, visible)
        }
        println("ptc rejected exhausted calls, exact/elapsed wall clock, cancelled slot and absent budget with no SQLite changes")
    }

    @Test fun subagentAllowanceReservesOnlyRoundUsingObservedParentSpend() = runBlocking {
        val limits = budget.copy(
            maxRounds = 3,
            maxCostMicrosUsd = 26,
            pricing = ChatTokenPricing(1_000_000, 1_000_000, cacheHitMicrosPerMillion = 2_000_001, cacheWriteMicrosPerMillion = 3_000_001),
            treeLimits = ChatTreeLimits(maxToolCalls = 1uL, maxTokens = 20uL, maxWallClockSecs = 3uL),
        )
        val at = now.plusSeconds(1).plusNanos(234_567_891)
        val deadline = now.plusSeconds(3)
        open("subagent-live").use { db ->
            val store = store(db)
            val plan = begin(store, limits)
            val slot = plan.slots.single()
            store.reserveToolBatch(plan, slot, 1, now)
            store.publishToolBatch(plan, slot, tools.take(1), now)
            val visible = checkNotNull(store.readback(task, 1))
            val before = budgetState(db)
            assertEquals(1uL, before.tree.readUnsigned("toolCalls"))
            val observed = usage(5, 2).copy(cachedTokens = 0, cacheWriteTokens = 0)
            val first = store.reserveSubagentAllowance(plan, slot, ChatSubagentAllowanceRequest(4uL, 120_000), observed, at)
            val reserved = budgetState(db)
            val tree = JsonValue.Object.from(before.tree.asMap() + ("wallClockSecs" to JsonValue.integer(1)))
            assertEquals(before.copy(tree = tree, updatedAt = at.toString(), spent = before.spent.copy(rounds = 2)), reserved)
            assertEquals(limits, first.budget)
            assertEquals(deadline, first.deadline)
            assertEquals(Duration.between(at, deadline).toMillis(), first.workerMillis)
            assertEquals(4uL, first.tokens)
            assertPtcVisibleUnchanged(store, visible)
            assertEquals(0L, db.query("SELECT count(*) FROM __android_chat_variant_usage") { it.long(0) }.single())

            val afterChild = usage(8, 3).copy(cachedTokens = 0, cacheWriteTokens = 0)
            assertSubagentRejectionUnchanged(db, store) {
                assertBudgetError("TOKENS") {
                    store.reserveSubagentAllowance(plan, slot, ChatSubagentAllowanceRequest(10uL, 250), afterChild, at)
                }
                assertBudgetError("COST") {
                    store.reserveSubagentAllowance(plan, slot, ChatSubagentAllowanceRequest(5uL, 250), afterChild, at)
                }
            }
            val later = now.plusSeconds(2).plusMillis(100)
            val second = store.reserveSubagentAllowance(plan, slot, ChatSubagentAllowanceRequest(3uL, 250), afterChild, later)
            assertEquals(deadline, second.deadline)
            assertEquals(250L, second.workerMillis)
            val finalUsage = usage(9, 4).copy(cachedTokens = 0, cacheWriteTokens = 0)
            assertSubagentRejectionUnchanged(db, store) {
                assertBudgetError("ROUNDS") {
                    store.reserveSubagentAllowance(plan, slot, ChatSubagentAllowanceRequest(1uL, 250), finalUsage, later)
                }
            }
            repeat(2) { store.settle(plan, slot, ChatVariantOutcome(ChatVariantPhase.SUCCESS, finalUsage), later) }
            val settled = budgetState(db)
            assertEquals(ChatBudgetConsumption(rounds = 3, costMicrosUsd = 13), settled.spent)
            assertEquals(9uL, settled.tree.readUnsigned("tokensIn"))
            assertEquals(4uL, settled.tree.readUnsigned("tokensOut"))
            assertEquals(1uL, settled.tree.readUnsigned("toolCalls"))
            assertNull(settled.owner)
            val usageRows = db.query("SELECT prompt_tokens,completion_tokens,total_tokens FROM __android_chat_variant_usage") {
                listOf(it.long(0), it.long(1), it.long(2))
            }
            assertEquals(listOf(listOf(9L, 4L, 13L)), usageRows)
        }
    }

    @Test fun subagentAllowanceRejectsMissingBudgetUsageAndExpiredParentWithoutWrites() = runBlocking {
        val quota = ChatSubagentAllowanceRequest(1uL, 120_000)
        val completeUsage = usage(2, 1)
        open("subagent-no-budget").use { db ->
            val store = store(db)
            val plan = begin(store, null)
            assertSubagentRejectionUnchanged(db, store) {
                assertBudgetError("REQUIRED") { store.reserveSubagentAllowance(plan, plan.slots.single(), quota, completeUsage, now) }
            }
        }
        open("subagent-fenced").use { db ->
            val store = store(db)
            val plan = begin(store, budget.copy(treeLimits = ChatTreeLimits(maxWallClockSecs = 3uL)))
            val slot = plan.slots.single()
            for (partial in listOf(null, completeUsage.copy(completionTokens = null, totalTokens = null))) {
                assertSubagentRejectionUnchanged(db, store) {
                    assertBudgetError("USAGE_MISSING") { store.reserveSubagentAllowance(plan, slot, quota, partial, now) }
                }
            }
            for (at in listOf(now.plusSeconds(3), now.plusSeconds(3).plusMillis(1))) {
                assertSubagentRejectionUnchanged(db, store) {
                    assertBudgetError("TIME") { store.reserveSubagentAllowance(plan, slot, quota, completeUsage, at) }
                }
            }
            store.settle(plan, slot, ChatVariantOutcome(ChatVariantPhase.CANCELLED), now)
            assertSubagentRejectionUnchanged(db, store) {
                assertNotStreaming { store.reserveSubagentAllowance(plan, slot, quota, completeUsage, now) }
            }
        }
    }

    private suspend fun assertSubagentRejectionUnchanged(db: SqlDatabase, store: SqlChatGenerationStore, action: suspend () -> Unit) {
        val stored = subagentBudgetBytes(db)
        val visible = checkNotNull(store.readback(task, 1))
        action()
        assertEquals(stored, subagentBudgetBytes(db))
        assertPtcVisibleUnchanged(store, visible)
    }

    private fun subagentBudgetBytes(db: SqlDatabase) = db.query(
        """SELECT json_array('tree',root_id,limits_json,usage_json,updated_at) FROM budget_snapshots
           UNION ALL SELECT json_array('owner',root_id,limits_json,rounds,cost_micros_usd,cost_unknown,active_task,active_generation,
               active_pricing) FROM __android_chat_budget
           UNION ALL SELECT json_array('usage',task_id,generation,variant_id,session_id,provider,model,api_config_id,adapter,
               prompt_tokens,completion_tokens,total_tokens,reasoning_tokens,cached_tokens,cache_write_tokens,token_source,state,
               created_at,cost_estimate,acknowledged) FROM __android_chat_variant_usage ORDER BY 1""",
    ) { it.text(0) }

    private suspend fun assertPtcRejectionUnchanged(db: SqlDatabase, store: SqlChatGenerationStore, action: suspend () -> Unit) {
        val before = budgetState(db)
        val visible = checkNotNull(store.readback(task, 1))
        action()
        assertEquals(before, budgetState(db))
        assertPtcVisibleUnchanged(store, visible)
    }

    private suspend fun assertPtcVisibleUnchanged(store: SqlChatGenerationStore, before: ChatGenerationReadback) {
        val after = checkNotNull(store.readback(task, 1))
        assertEquals(before.assistant, after.assistant)
        assertEquals(before.blocks, after.blocks)
    }

    private fun ptcBudgetRowCounts(db: SqlDatabase): Pair<Long, Long> = db.query(
        "SELECT (SELECT COUNT(*) FROM budget_snapshots),(SELECT COUNT(*) FROM __android_chat_budget)",
    ) { it.long(0) to it.long(1) }.single()

    private suspend fun assertOrderedRows(store: SqlChatGenerationStore, plan: ChatGenerationPlan, batch: List<ChatGenerationToolBlock>) {
        val (first, sibling) = plan.slots
        val read = checkNotNull(store.readback(task, 1))
        val expected = listOf("blk_before") + batch.map { it.id } + listOf("blk_after", "blk_sibling")
        assertEquals(expected, read.blocks.map { it.id })
        assertEquals(expected.indices.map(Int::toLong), read.blocks.map { it.blockIndex })
        assertEquals(expected, read.assistant.blockIds)
        assertEquals(listOf(expected.dropLast(1), listOf("blk_sibling")), read.assistant.variantItems()!!.map { it.blockIds })
        assertEquals(expected.dropLast(1).map { first.id } + sibling.id, read.blocks.map { it.details.variantId })
        assertEquals(listOf("before", "after", "sibling"), read.blocks.mapNotNull { it.details.content })
        val rows = read.blocks.filter { it.type == "mcp_tool" }
        assertEquals(batch.map { it.callId }, rows.map { it.storage.toolCallId })
        assertEquals(batch.map { it.name }, rows.map { it.details.toolName })
        assertEquals(batch.map { it.input }, rows.map { it.details.toolInput })
        assertEquals(batch.map { it.output }, rows.map { it.details.toolOutput })
        assertEquals(listOf("success", "success", "error"), rows.map { it.status })
        assertEquals(batch.map { it.error }, rows.map { it.details.error })
        assertTrue(rows.all { it.storage.roundText == null })
    }

    private suspend fun begin(store: SqlChatGenerationStore, vararg budgets: ChatRunBudget?): ChatGenerationPlan {
        val models = budgets.map { ChatGenerationModel("m", "cfg", JsonValue.Object.EMPTY, it) }
        val request = ChatGenerationRequest("rounds", session, null, ChatGenerationIntent.Send("sum"), models)
        return ChatGenerationPlanner.plan(store.source(session), request, task, 1, now).also { plan ->
            store.begin(plan)
            for (slot in plan.slots) store.start(plan, slot, now)
        }
    }

    private fun budgetState(db: SqlDatabase): BudgetState = db.query(
        """SELECT s.usage_json,s.updated_at,s.limits_json,b.limits_json,b.rounds,b.cost_micros_usd,b.cost_unknown,
                  b.active_task,b.active_generation,b.active_pricing
           FROM budget_snapshots s JOIN __android_chat_budget b ON s.root_id=b.root_id WHERE s.root_id=?""",
        listOf(text(budget.rootId)),
    ) { row ->
        BudgetState(
            jsonObject(row.text(0)),
            row.text(1),
            row.text(2),
            row.text(3),
            ChatBudgetConsumption(row.long(4), row.long(5), row.long(6) != 0L),
            if (row.isNull(7)) null else row.text(7) to row.long(8),
            if (row.isNull(9)) null else row.text(9),
        )
    }.single()

    private suspend fun assertNotStreaming(action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals("variant is not streaming", failure?.message)
    }

    private suspend fun assertBudgetError(cause: String, action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull()
        assertEquals("CHAT_BUDGET_$cause", (failure as? DstuException)?.error?.code)
    }

    private suspend fun assertToolCountDenied(action: suspend () -> Unit) {
        val failure = runCatching { action() }.exceptionOrNull() as? DstuException
        assertEquals(com.deepstudent.core.common.error.DstuErrorKind.UNAVAILABLE, failure?.error?.kind)
    }

    private fun open(name: String = "chat_v2") = DatabaseFactory.openShared(root.resolve("$name.db"), SharedDatabase.CHAT_V2, migrations)
    private fun store(db: SqlDatabase) = SqlChatGenerationStore({ db }, ChatRunBudgetPolicy)
    private fun block(id: String, value: String) = ChatTurnBlock(id, ChatTurnBlockKind.CONTENT, value)
    private fun usage(input: Long, output: Long) = ChatTurnUsage(
        ChatTurnUsageMetadata("test", "m", "cfg", "adapter"),
        input,
        output,
        input + output,
    )
    private fun jsonObject(value: String) = JsonValue.parseObject(value)
    private fun JsonValue.Object.withToolCalls(count: Long) = JsonValue.Object.from(asMap() + ("toolCalls" to JsonValue.integer(count)))

    private data class BudgetState(
        val tree: JsonValue.Object,
        val updatedAt: String,
        val limits: String,
        val localLimits: String,
        val spent: ChatBudgetConsumption,
        val owner: Pair<String, Long>?,
        val pricing: String?,
    )
}
