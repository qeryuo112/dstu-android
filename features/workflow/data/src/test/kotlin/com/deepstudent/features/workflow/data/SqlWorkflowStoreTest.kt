package com.deepstudent.features.workflow.data

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowComparison
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowLogic
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowPosition
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class SqlWorkflowStoreTest {
    private val root = Files.createTempDirectory("s325-workflow").toFile()
    private val now = Instant.parse("2026-12-07T00:00:00Z")

    @After
    fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun draftSurvivesReopenWithExactValuesAndOrder() = runBlocking {
        val nested = JsonValue.parseObject("""{"ref":"ordinary-json-key","deep":[{"literal":{"x":1}}]}""")
        val big = JsonValue.integer(9007199254740993L)
        val graph = WorkflowGraph(
            nodes = listOf(
                trigger("manual"),
                WorkflowNode(
                    "calc",
                    "计算",
                    WorkflowAction.Tool(
                        "calc",
                        mapOf(
                            "big" to WorkflowValue.Literal(big),
                            "nothing" to WorkflowValue.Literal(JsonValue.Null),
                            "nested" to WorkflowValue.Literal(nested),
                        ),
                    ),
                    WorkflowPosition(12, -34),
                ),
                WorkflowNode(
                    "check",
                    "检查",
                    WorkflowAction.Condition(
                        WorkflowValue.NodeOutput("calc"),
                        WorkflowComparison.CONTAINS,
                        WorkflowValue.Literal(JsonValue.text("ok")),
                    ),
                    WorkflowPosition(120, 40),
                ),
                WorkflowNode(
                    "save",
                    "保存",
                    WorkflowAction.Agent(WorkflowValue.Literal(JsonValue.text("请保存结果"))),
                    WorkflowPosition(220, 40),
                ),
                WorkflowNode(
                    "extract",
                    "提取",
                    WorkflowAction.Extract(
                        WorkflowExtraction.Concat(
                            listOf(
                                WorkflowValue.NodeOutput("calc"),
                                WorkflowValue.Literal(JsonValue.text("-")),
                                WorkflowValue.NodeOutput("check"),
                            ),
                        ),
                    ),
                    WorkflowPosition(320, 80),
                ),
            ),
            edges = listOf(
                edge("manual", "calc", WorkflowEdgeRule.TextMatch("start|begin")),
                edge("calc", "check", WorkflowEdgeRule.BooleanResult(true)),
                edge("check", "save", WorkflowEdgeRule.TextMatch("ok.*")),
                edge("check", "extract", WorkflowEdgeRule.OnSuccess),
            ),
        )
        val expected = WorkflowDraft("流程 定义", "第一行\n第二行", graph, true)
        val at = Instant.parse("2026-12-07T03:04:05.678Z")
        val id = open().use { db ->
            val created = SqlWorkflowStore(db).create(WorkflowDraft("  流程 定义  ", "第一行\n第二行", graph, true), at)
            assertEquals(1L, created.revision)
            assertEquals(at, created.createdAt)
            assertEquals(at, created.updatedAt)
            assertEquals(expected, created.draft)
            created.id
        }

        open().use { db ->
            val store = SqlWorkflowStore(db)
            val loaded = store.get(id)!!
            assertEquals(id, loaded.id)
            assertEquals(1L, loaded.revision)
            assertEquals(at, loaded.createdAt)
            assertEquals(at, loaded.updatedAt)
            assertEquals(expected, loaded.draft)
            assertEquals(listOf("manual", "calc", "check", "save", "extract"), loaded.draft.graph.nodes.map { it.id })
            assertEquals(graph.edges, loaded.draft.graph.edges)

            val calc = loaded.draft.graph.nodes.single { it.id == "calc" }.action as WorkflowAction.Tool
            assertEquals(big, (calc.arguments["big"] as WorkflowValue.Literal).value)
            assertEquals(JsonValue.Null, (calc.arguments["nothing"] as WorkflowValue.Literal).value)
            assertEquals(nested, (calc.arguments["nested"] as WorkflowValue.Literal).value)
            val extract = loaded.draft.graph.nodes.single { it.id == "extract" }.action as WorkflowAction.Extract
            val concat = extract.operation as WorkflowExtraction.Concat
            assertEquals(WorkflowValue.NodeOutput("calc"), concat.values.first())
            assertEquals(WorkflowValue.NodeOutput("check"), concat.values.last())

            val row = db.query(
                "SELECT created_at_ms,updated_at_ms,revision,id FROM workflow_graphs WHERE id=?",
                listOf(SqlValue.Text(id)),
            ) { listOf(it.long(0), it.long(1), it.long(2), it.text(3)) }.single()
            assertEquals(at.toEpochMilli(), row[0])
            assertEquals(at.toEpochMilli(), row[1])
            assertEquals(1L, row[2])
            assertEquals(id, row[3])
            assertEquals(listOf(id), store.list().map { it.id })
        }
    }

    @Test
    fun everyActionExtractionAndEdgeRuleVariantRoundTrips() = runBlocking {
        val graphs = mutableListOf<WorkflowGraph>()
        WorkflowTrigger.entries.forEach { kind ->
            graphs += WorkflowGraph(listOf(trigger("manual", kind)), emptyList())
        }
        WorkflowComparison.entries.forEach { operator ->
            graphs += graphWith(
                WorkflowAction.Condition(
                    WorkflowValue.NodeOutput("source"),
                    operator,
                    WorkflowValue.Literal(JsonValue.text("right")),
                ),
            )
        }
        WorkflowLogic.entries.forEach { graphs += graphWith(WorkflowAction.Logic(it)) }
        graphs += graphWith(
            WorkflowAction.Tool(
                "calc",
                mapOf(
                    "null" to WorkflowValue.Literal(JsonValue.Null),
                    "ref" to WorkflowValue.NodeOutput("source"),
                ),
            ),
        )
        graphs += graphWith(WorkflowAction.Agent(WorkflowValue.NodeOutput("source")))
        extractionCases().forEach { graphs += graphWith(WorkflowAction.Extract(it)) }
        edgeRuleCases().forEach { rule ->
            graphs += WorkflowGraph(
                listOf(trigger("manual"), toolNode("a"), toolNode("b")),
                listOf(edge("manual", "a"), edge("a", "b", rule)),
            )
        }

        open().use { db ->
            val store = SqlWorkflowStore(db)
            graphs.forEachIndexed { index, graph ->
                val draft = WorkflowDraft("case-$index", "描述 $index", graph, index % 2 == 0)
                val created = store.create(draft, now.plusMillis(index.toLong()))
                assertEquals(draft, store.get(created.id)!!.draft)
            }
            assertEquals(graphs.size, store.list().size)
        }
    }

    @Test
    fun invalidGraphAndStaleRevisionsDoNotChangeStoredRows() = runBlocking {
        open().use { db ->
            val store = SqlWorkflowStore(db)
            val at = Instant.parse("2026-12-07T05:00:00Z")
            val valid = WorkflowDraft("有效图", "描述", linearGraph(), true)
            val created = store.create(valid, at)
            val before = row(db, created.id)

            for (invalidName in listOf(" ", "名".repeat(101), "\uD800")) {
                val failure = expectFailure { store.create(valid.copy(name = invalidName), at) }
                assertEquals("WORKFLOW_INVALID", failure.error.code)
            }
            val longDescription = expectFailure { store.create(valid.copy(description = "述".repeat(4001)), at) }
            assertEquals("WORKFLOW_INVALID", longDescription.error.code)
            assertEquals(1L, db.query("SELECT count(*) FROM workflow_graphs") { it.long(0) }.single())

            val cycleFailure = expectFailure {
                store.update(created.id, created.revision, valid.copy(graph = cyclicGraph()), at.plusSeconds(1))
            }
            assertEquals("WORKFLOW_INVALID", cycleFailure.error.code)
            assertEquals("CYCLE", cycleFailure.error.details["graphError"])
            assertEquals(before, row(db, created.id))

            val updated = store.update(created.id, created.revision, valid.copy(name = "第二版"), at.plusSeconds(2))
            assertEquals(2L, updated.revision)
            assertEquals(at, updated.createdAt)
            assertEquals(at.plusSeconds(2), updated.updatedAt)
            assertEquals("第二版", updated.draft.name)

            val staleUpdate = expectFailure {
                store.update(created.id, created.revision, valid.copy(name = "陈旧"), at.plusSeconds(3))
            }
            assertEquals("WORKFLOW_VERSION_CONFLICT", staleUpdate.error.code)
            val staleDelete = expectFailure { store.delete(created.id, created.revision) }
            assertEquals("WORKFLOW_VERSION_CONFLICT", staleDelete.error.code)

            val after = store.get(created.id)!!
            assertEquals(2L, after.revision)
            assertEquals("第二版", after.draft.name)
            assertEquals(at, after.createdAt)
            assertEquals(at.plusSeconds(2), after.updatedAt)
            assertEquals(2L, row(db, created.id)[4])

            assertNull(store.get("workflow-missing"))
            assertEquals(1L, db.query("SELECT count(*) FROM workflow_graphs") { it.long(0) }.single())

            val second = store.create(valid.copy(name = "同刻甲"), at.plusSeconds(10))
            val third = store.create(valid.copy(name = "同刻乙"), at.plusSeconds(10))
            assertEquals(listOf(second.id, third.id).sorted(), store.list().take(2).map { it.id })
            assertEquals(3L, db.query("SELECT count(*) FROM workflow_graphs") { it.long(0) }.single())
        }
    }

    private fun open(): SqlDatabase = DatabaseFactory.openLocal(root.resolve("workflow.db"))

    private fun row(db: SqlDatabase, id: String): List<Any?> = db.query(
        "SELECT name,description,graph_json,enabled,revision,created_at_ms,updated_at_ms FROM workflow_graphs WHERE id=?",
        listOf(SqlValue.Text(id)),
    ) {
        listOf(it.text(0), it.text(1), it.text(2), it.long(3), it.long(4), it.long(5), it.long(6))
    }.single()

    private suspend fun expectFailure(block: suspend () -> Unit): DstuException {
        try {
            block()
        } catch (failure: DstuException) {
            return failure
        }
        fail("expected DstuException")
        throw AssertionError("expected DstuException")
    }

    private fun graphWith(action: WorkflowAction): WorkflowGraph = WorkflowGraph(
        listOf(trigger("manual"), toolNode("source"), WorkflowNode("test", "测试", action)),
        listOf(edge("manual", "source")),
    )

    private fun extractionCases(): List<WorkflowExtraction> = listOf(
        WorkflowExtraction.Regex(WorkflowValue.NodeOutput("source"), "(a)(b)", 2, "默认"),
        WorkflowExtraction.Regex(WorkflowValue.NodeOutput("source"), "a+"),
        WorkflowExtraction.Json(WorkflowValue.NodeOutput("source"), "$.a", "默认"),
        WorkflowExtraction.Json(WorkflowValue.NodeOutput("source"), "$.b"),
        WorkflowExtraction.Substring(WorkflowValue.NodeOutput("source"), 1, 3, "默认"),
        WorkflowExtraction.Substring(WorkflowValue.NodeOutput("source"), 2),
        WorkflowExtraction.Concat(
            listOf(WorkflowValue.NodeOutput("source"), WorkflowValue.Literal(JsonValue.integer(7))),
        ),
        WorkflowExtraction.RandomInt(1, 10, 7),
        WorkflowExtraction.RandomInt(-5, 5),
        WorkflowExtraction.RandomString(8, "abc", "fixed"),
        WorkflowExtraction.RandomString(4, "xyz"),
    )

    private fun edgeRuleCases(): List<WorkflowEdgeRule> = listOf(
        WorkflowEdgeRule.Default,
        WorkflowEdgeRule.OnSuccess,
        WorkflowEdgeRule.OnError,
        WorkflowEdgeRule.BooleanResult(true),
        WorkflowEdgeRule.BooleanResult(false),
        WorkflowEdgeRule.TextMatch("ok|done"),
    )

    private fun linearGraph(): WorkflowGraph = WorkflowGraph(
        listOf(trigger("manual"), toolNode("a"), toolNode("b")),
        listOf(edge("manual", "a"), edge("a", "b")),
    )

    private fun cyclicGraph(): WorkflowGraph = WorkflowGraph(
        listOf(trigger("manual"), toolNode("a"), toolNode("b")),
        listOf(edge("manual", "a"), edge("a", "b"), edge("b", "a")),
    )

    private fun trigger(id: String, kind: WorkflowTrigger = WorkflowTrigger.MANUAL): WorkflowNode =
        WorkflowNode(id, id, WorkflowAction.Trigger(kind), WorkflowPosition(0, 0))

    private fun toolNode(id: String): WorkflowNode = WorkflowNode(id, id, WorkflowAction.Tool("tool", emptyMap()), WorkflowPosition(0, 0))

    private fun edge(from: String, to: String, rule: WorkflowEdgeRule = WorkflowEdgeRule.Default): WorkflowEdge =
        WorkflowEdge(from, to, rule)
}
