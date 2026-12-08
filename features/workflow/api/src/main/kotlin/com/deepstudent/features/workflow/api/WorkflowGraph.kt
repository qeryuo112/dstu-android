package com.deepstudent.features.workflow.api

data class WorkflowGraph(val nodes: List<WorkflowNode>, val edges: List<WorkflowEdge>)

data class WorkflowNode(
    val id: String,
    val name: String,
    val action: WorkflowAction,
    val position: WorkflowPosition = WorkflowPosition(0, 0),
)

data class WorkflowPosition(val x: Int, val y: Int)

data class WorkflowEdge(val from: String, val to: String, val rule: WorkflowEdgeRule = WorkflowEdgeRule.Default)
