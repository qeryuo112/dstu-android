package com.deepstudent.features.workflow.ui

import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowEdge
import com.deepstudent.features.workflow.api.WorkflowEdgeRule
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowNode
import com.deepstudent.features.workflow.api.WorkflowPosition
import com.deepstudent.features.workflow.api.WorkflowStore
import com.deepstudent.features.workflow.api.WorkflowTrigger
import com.deepstudent.features.workflow.api.WorkflowValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class WorkflowEditorDraft(
    val id: String?,
    val revision: Long,
    val name: String,
    val description: String,
    val enabled: Boolean,
    val graph: WorkflowGraph,
)

internal data class WorkflowEditorViewState(
    val loading: Boolean = false,
    val definitions: List<WorkflowDefinition> = emptyList(),
    val editor: WorkflowEditorDraft? = null,
    val saving: Boolean = false,
    val errorCode: String? = null,
    val editingNode: WorkflowNode? = null,
    val nodeDialogOpen: Boolean = false,
)

internal class WorkflowEditorController(
    private val store: WorkflowStore,
    private val availableTools: List<String>,
    private val now: () -> Instant = Instant::now,
) {
    private val mutableState = MutableStateFlow(WorkflowEditorViewState())
    val state: StateFlow<WorkflowEditorViewState> = mutableState.asStateFlow()
    private val saveInFlight = AtomicBoolean(false)

    suspend fun refresh() {
        mutableState.update { it.copy(loading = true, errorCode = null) }
        try {
            val definitions = store.list()
            mutableState.update { it.copy(loading = false, definitions = definitions) }
        } catch (cancelled: CancellationException) {
            mutableState.update { it.copy(loading = false) }
            throw cancelled
        } catch (failure: Exception) {
            mutableState.update { it.copy(loading = false, errorCode = errorCodeOf(failure)) }
        }
    }

    fun newDraft() {
        if (mutableState.value.saving) return
        mutableState.update {
            it.copy(
                editor = WorkflowEditorDraft(
                    id = null,
                    revision = 0L,
                    name = "",
                    description = "",
                    enabled = false,
                    graph = WorkflowGraph(
                        nodes = listOf(newTriggerNode()),
                        edges = emptyList(),
                    ),
                ),
                errorCode = null,
            )
        }
    }

    suspend fun open(id: String) {
        if (mutableState.value.saving) return
        mutableState.update { it.copy(loading = true, errorCode = null) }
        try {
            val definition = store.get(id)
            mutableState.update { current ->
                current.copy(
                    loading = false,
                    editor = definition?.let(::draftOf) ?: current.editor,
                    errorCode = if (definition == null) "WORKFLOW_NOT_FOUND" else null,
                )
            }
        } catch (cancelled: CancellationException) {
            mutableState.update { it.copy(loading = false) }
            throw cancelled
        } catch (failure: Exception) {
            mutableState.update { it.copy(loading = false, errorCode = errorCodeOf(failure)) }
        }
    }

    fun rename(name: String) {
        edit { it.copy(name = name) }
    }

    fun closeEditor() {
        if (mutableState.value.saving) return
        mutableState.update { it.copy(editor = null, errorCode = null) }
    }

    fun describe(note: String) {
        edit { it.copy(description = note) }
    }

    fun setEnabled(enabled: Boolean) {
        edit { it.copy(enabled = enabled) }
    }

    fun addTool(name: String, args: JsonValue.Object): String {
        if (name !in availableTools || isSaving()) return ""
        return addNode(
            name = name,
            action = WorkflowAction.Tool(
                name = name,
                arguments = args.asMap().mapValues { (_, value) -> WorkflowValue.Literal(value) },
            ),
            position = WorkflowPosition(0, 0),
        )
    }

    fun addNode(name: String, action: WorkflowAction, position: WorkflowPosition = WorkflowPosition(0, 0)): String {
        if (isSaving() || mutableState.value.editor == null) return ""
        val id = "node_${UUID.randomUUID().toString().take(8)}"
        val node = WorkflowNode(id = id, name = name, action = action, position = position)
        edit { current -> current.copy(graph = current.graph.copy(nodes = current.graph.nodes + node)) }
        return id
    }

    fun updateNode(id: String, name: String, action: WorkflowAction, position: WorkflowPosition) {
        if (isSaving()) return
        edit { current ->
            val nodes = current.graph.nodes.map { node ->
                if (node.id == id) WorkflowNode(id = id, name = name, action = action, position = position) else node
            }
            current.copy(graph = current.graph.copy(nodes = nodes))
        }
    }

    fun editingNode(node: WorkflowNode?) {
        if (isSaving()) return
        mutableState.update { it.copy(editingNode = node, nodeDialogOpen = true, errorCode = null) }
    }

    fun cancelNodeEdit() {
        if (isSaving()) return
        mutableState.update { it.copy(editingNode = null, nodeDialogOpen = false) }
    }

    fun commitNode(existingId: String?, form: NodeForm) {
        if (isSaving()) return
        val action = form.toAction()
        if (existingId == null) {
            addNode(form.name, action, form.toPosition())
        } else {
            updateNode(existingId, form.name, action, form.toPosition())
        }
        mutableState.update { it.copy(editingNode = null, nodeDialogOpen = false) }
    }

    fun connect(from: String, to: String) {
        connect(from, to, WorkflowEdgeRule.Default)
    }

    fun connect(from: String, to: String, rule: WorkflowEdgeRule) {
        if (isSaving()) return
        edit { current ->
            val ids = current.graph.nodes.mapTo(HashSet()) { it.id }
            if (from !in ids || to !in ids || from == to) return@edit current
            val edge = WorkflowEdge(from, to, rule)
            if (edge in current.graph.edges) return@edit current
            current.copy(graph = current.graph.copy(edges = current.graph.edges + edge))
        }
    }

    fun connectRule(from: String, to: String, ruleType: String, pattern: String) {
        connect(from, to, edgeRule(ruleType, expected = true, pattern = pattern))
    }

    fun removeNode(id: String) {
        if (isSaving()) return
        edit { current ->
            current.copy(
                graph = WorkflowGraph(
                    nodes = current.graph.nodes.filterNot { it.id == id },
                    edges = current.graph.edges.filterNot { it.from == id || it.to == id },
                ),
            )
        }
    }

    fun removeEdge(from: String, to: String) {
        if (isSaving()) return
        edit { current ->
            current.copy(
                graph = current.graph.copy(
                    edges = current.graph.edges.filterNot { it.from == from && it.to == to && it.rule == WorkflowEdgeRule.Default },
                ),
            )
        }
    }

    fun removeEdge(edge: WorkflowEdge) {
        if (isSaving()) return
        edit { current -> current.copy(graph = current.graph.copy(edges = current.graph.edges.filterNot { it == edge })) }
    }

    suspend fun save() {
        val snapshot = mutableState.value
        val editor = snapshot.editor ?: return
        if (!saveInFlight.compareAndSet(false, true)) return
        mutableState.update { it.copy(saving = true, errorCode = null) }
        val draft = WorkflowDraft(editor.name.trim(), editor.description, editor.graph, editor.enabled)
        try {
            val saved = if (editor.id == null) {
                store.create(draft, now())
            } else {
                store.update(editor.id, editor.revision, draft, now())
            }
            mutableState.update { current ->
                current.copy(
                    saving = false,
                    editor = draftOf(saved),
                    definitions = current.definitions.replace(saved),
                )
            }
        } catch (cancelled: CancellationException) {
            mutableState.update { it.copy(saving = false) }
            throw cancelled
        } catch (failure: Exception) {
            mutableState.update { it.copy(saving = false, errorCode = errorCodeOf(failure)) }
        } finally {
            saveInFlight.set(false)
        }
    }

    private fun isSaving(): Boolean = mutableState.value.saving

    private fun newTriggerNode(): WorkflowNode = WorkflowNode(
        id = "node_${UUID.randomUUID().toString().take(8)}",
        name = "Manual trigger",
        action = WorkflowAction.Trigger(WorkflowTrigger.MANUAL),
        position = WorkflowPosition(0, 0),
    )

    private fun draftOf(definition: WorkflowDefinition): WorkflowEditorDraft = WorkflowEditorDraft(
        id = definition.id,
        revision = definition.revision,
        name = definition.draft.name,
        description = definition.draft.description,
        enabled = definition.draft.enabled,
        graph = definition.draft.graph,
    )

    private fun edit(transform: (WorkflowEditorDraft) -> WorkflowEditorDraft) {
        if (isSaving()) return
        mutableState.update { current ->
            val editor = current.editor ?: return@update current
            current.copy(editor = transform(editor), errorCode = null)
        }
    }

    private fun errorCodeOf(failure: Exception): String = if (failure is DstuException) failure.error.code else "WORKFLOW_IO_FAILED"

    private fun List<WorkflowDefinition>.replace(definition: WorkflowDefinition): List<WorkflowDefinition> =
        if (any { it.id == definition.id }) map { if (it.id == definition.id) definition else it } else this + definition
}
