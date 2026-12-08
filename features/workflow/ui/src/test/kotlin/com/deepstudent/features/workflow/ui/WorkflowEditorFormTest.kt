package com.deepstudent.features.workflow.ui

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowEditorFormTest {
    @Test
    fun nodeFormRoundTripsEveryActionAndKeepsExactValues() {
        val source = WorkflowValue.NodeOutput("producer")
        val literal = WorkflowValue.Literal(JsonValue.integer(9007199254740993L))
        val cases = listOf(
            NodeForm.new(listOf("builtin-script_add"), listOf("producer")).copy(
                kind = NodeKind.TOOL,
                tool = ToolForm("builtin-script_add", listOf("a" to ValueForm.of(literal), "b" to ValueForm.of(source))),
            ).toAction(),
            NodeForm.new(emptyList(), emptyList()).copy(kind = NodeKind.TRIGGER_MANUAL).toAction(),
            NodeForm.new(emptyList(), emptyList()).copy(kind = NodeKind.TRIGGER_SCHEDULE).toAction(),
            NodeForm.new(emptyList(), emptyList()).copy(
                kind = NodeKind.AGENT,
                values = NodeForm.new(emptyList(), emptyList()).values.copy(agentPrompt = ValueForm.of(source)),
            ).toAction(),
            NodeForm.new(emptyList(), emptyList()).let { base ->
                base.copy(
                    kind = NodeKind.CONDITION,
                    values = base.values.copy(conditionLeft = ValueForm.of(source), conditionRight = ValueForm.of(literal)),
                )
            }.toAction(),
            NodeForm.new(emptyList(), emptyList()).copy(kind = NodeKind.LOGIC).toAction(),
            NodeForm.new(emptyList(), listOf("producer")).copy(
                kind = NodeKind.EXTRACT,
                extraction = ExtractionForm.Regex(ValueForm.of(source), "(a)", "2", "兜底"),
            ).toAction(),
            NodeForm.new(emptyList(), listOf("producer")).copy(
                kind = NodeKind.EXTRACT,
                extraction = ExtractionForm.Json(ValueForm.of(source), "$.a", "缺省"),
            ).toAction(),
            NodeForm.new(emptyList(), listOf("producer")).copy(
                kind = NodeKind.EXTRACT,
                extraction = ExtractionForm.Substring(ValueForm.of(source), "1", "3", "缺省"),
            ).toAction(),
            NodeForm.new(emptyList(), emptyList()).copy(
                kind = NodeKind.EXTRACT,
                extraction = ExtractionForm.Concat(listOf(ValueForm.of(source), ValueForm.of(literal))),
            ).toAction(),
            NodeForm.new(emptyList(), emptyList()).copy(
                kind = NodeKind.EXTRACT,
                extraction = ExtractionForm.RandomInt("-5", "5", "7"),
            ).toAction(),
            NodeForm.new(emptyList(), emptyList()).copy(
                kind = NodeKind.EXTRACT,
                extraction = ExtractionForm.RandomString("8", "abc", "fixed"),
            ).toAction(),
        )
        cases.forEach { action ->
            val node = WorkflowNode("node_x", "名称", action)
            assertEquals(action, NodeForm.from(node).toAction())
        }
        assertTrue(cases[0] is WorkflowAction.Tool)
    }

    @Test
    fun extractionDefaultsAndMissingValuesStayUnchanged() {
        val regex = WorkflowExtraction.Regex(WorkflowValue.NodeOutput("producer"), "(a)", 2, "旧值")
        val form = NodeForm.from(
            WorkflowNode(
                "node_x",
                "名称",
                WorkflowAction.Extract(regex),
            ),
        )
        val extraction = form.extraction as ExtractionForm.Regex
        assertEquals("(a)", extraction.pattern)
        assertEquals("2", extraction.group)
        assertEquals("旧值", extraction.defaultValue)
        assertEquals(regex, (form.toAction() as WorkflowAction.Extract).operation)
    }

    @Test
    fun edgeRuleTypesMapToExactRules() {
        assertEquals(WorkflowEdgeRule.Default, edgeRule("default", true, ""))
        assertEquals(WorkflowEdgeRule.OnSuccess, edgeRule("on_success", true, ""))
        assertEquals(WorkflowEdgeRule.OnError, edgeRule("on_error", true, ""))
        assertEquals(WorkflowEdgeRule.BooleanResult(true), edgeRule("boolean_true", true, ""))
        assertEquals(WorkflowEdgeRule.BooleanResult(false), edgeRule("boolean_false", true, ""))
        assertEquals(WorkflowEdgeRule.TextMatch("ok|done"), edgeRule("text_match", true, "ok|done"))
    }

    @Test
    fun triggerKindsRoundTrip() {
        val manual = NodeForm.from(
            WorkflowNode(
                "m",
                "m",
                WorkflowAction.Trigger(WorkflowTrigger.MANUAL),
            ),
        )
        assertEquals(NodeKind.TRIGGER_MANUAL, manual.kind)
        val schedule = NodeForm.from(
            WorkflowNode(
                "s",
                "s",
                WorkflowAction.Trigger(WorkflowTrigger.SCHEDULE),
            ),
        )
        assertEquals(NodeKind.TRIGGER_SCHEDULE, schedule.kind)
    }
}
