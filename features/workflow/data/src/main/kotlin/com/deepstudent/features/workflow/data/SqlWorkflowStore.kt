package com.deepstudent.features.workflow.data

import com.deepstudent.core.common.error.DstuError
import com.deepstudent.core.common.error.DstuErrorKind
import com.deepstudent.core.common.error.DstuException
import com.deepstudent.core.common.error.errorFromThrowable
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.features.workflow.api.WorkflowAction
import com.deepstudent.features.workflow.api.WorkflowDefinition
import com.deepstudent.features.workflow.api.WorkflowDraft
import com.deepstudent.features.workflow.api.WorkflowExtraction
import com.deepstudent.features.workflow.api.WorkflowGraph
import com.deepstudent.features.workflow.api.WorkflowStore
import com.deepstudent.features.workflow.backend.WorkflowCompilation
import com.deepstudent.features.workflow.backend.WorkflowGraphCompiler
import com.deepstudent.features.workflow.data.codec.WorkflowGraphCodec
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import com.deepstudent.platform.database.SqlValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

class SqlWorkflowStore(private val database: SqlDatabase, private val logger: Logger = NoopLogger) : WorkflowStore {
    private val schemaReady = AtomicBoolean(false)
    private val codec = WorkflowGraphCodec()

    override suspend fun list(): List<WorkflowDefinition> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        ensureSchema()
        database.readSnapshot { readDefinitions() }
    }

    override suspend fun get(id: String): WorkflowDefinition? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        ensureSchema()
        database.readSnapshot { readDefinition(id) }
    }

    override suspend fun create(draft: WorkflowDraft, at: Instant): WorkflowDefinition {
        val id = UUID.randomUUID().toString()
        return withContext(Dispatchers.IO) {
            val prepared = prepare(draft)
            val started = System.nanoTime()
            val active = currentCoroutineContext()
            try {
                ensureSchema()
                val created = database.transaction {
                    active.ensureActive()
                    execute(
                        """INSERT INTO workflow_graphs(id,name,description,graph_json,enabled,revision,
                        created_at_ms,updated_at_ms) VALUES(?,?,?,?,?,1,?,?)
                        """.trimIndent(),
                        listOf(
                            text(id),
                            text(prepared.draft.name),
                            text(prepared.draft.description),
                            text(prepared.graphJson),
                            SqlValue.Integer(if (prepared.draft.enabled) 1L else 0L),
                            SqlValue.Integer(at.toEpochMilli()),
                            SqlValue.Integer(at.toEpochMilli()),
                        ),
                    )
                    active.ensureActive()
                    readDefinition(id) ?: notFound()
                }
                log("create", id, "success", started)
                created
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                logFailure("create", id, started, failure)
                throw failure
            }
        }
    }

    override suspend fun update(id: String, expectedRevision: Long, draft: WorkflowDraft, at: Instant): WorkflowDefinition =
        withContext(Dispatchers.IO) {
            val prepared = prepare(draft)
            if (expectedRevision <= 0L) versionConflict()
            val started = System.nanoTime()
            val active = currentCoroutineContext()
            try {
                ensureSchema()
                val updated = database.transaction {
                    active.ensureActive()
                    val current = requireRevision(id, expectedRevision)
                    execute(
                        """UPDATE workflow_graphs SET name=?,description=?,graph_json=?,enabled=?,revision=?,
                    updated_at_ms=? WHERE id=? AND revision=?
                        """.trimIndent(),
                        listOf(
                            text(prepared.draft.name),
                            text(prepared.draft.description),
                            text(prepared.graphJson),
                            SqlValue.Integer(if (prepared.draft.enabled) 1L else 0L),
                            SqlValue.Integer(nextRevision(current)),
                            SqlValue.Integer(at.toEpochMilli()),
                            text(id),
                            SqlValue.Integer(current),
                        ),
                    )
                    active.ensureActive()
                    readDefinition(id) ?: notFound()
                }
                log("update", id, "success", started)
                updated
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                logFailure("update", id, started, failure)
                throw failure
            }
        }

    override suspend fun delete(id: String, expectedRevision: Long): Unit = withContext(Dispatchers.IO) {
        if (expectedRevision <= 0L) versionConflict()
        val started = System.nanoTime()
        val active = currentCoroutineContext()
        try {
            ensureSchema()
            database.transaction {
                active.ensureActive()
                val current = requireRevision(id, expectedRevision)
                execute(
                    "DELETE FROM workflow_graphs WHERE id=? AND revision=?",
                    listOf(text(id), SqlValue.Integer(current)),
                )
                active.ensureActive()
            }
            log("delete", id, "success", started)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            logFailure("delete", id, started, failure)
            throw failure
        }
    }

    private fun ensureSchema() {
        if (schemaReady.get()) return
        database.execute(
            """CREATE TABLE IF NOT EXISTS workflow_graphs (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL,
            description TEXT NOT NULL, graph_json TEXT NOT NULL, enabled INTEGER NOT NULL CHECK(enabled IN (0,1)),
            revision INTEGER NOT NULL CHECK(revision > 0), created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL)
            """.trimIndent(),
        )
        schemaReady.set(true)
    }

    private fun prepare(draft: WorkflowDraft): PreparedDraft {
        val name = draft.name.trim()
        val nameLength = name.codePointCount(0, name.length)
        if (nameLength !in 1..MAX_NAME_CODE_POINTS) invalid("name")
        if (draft.description.codePointCount(0, draft.description.length) > MAX_DESCRIPTION_CODE_POINTS) {
            invalid("description")
        }
        if (!isWellFormedText(name) || !isWellFormedText(draft.description)) invalid("text")
        val frozen = freeze(draft.copy(name = name))
        when (val compilation = WorkflowGraphCompiler.compile(frozen.graph)) {
            is WorkflowCompilation.Rejected -> throw DstuException(
                DstuError(
                    "WORKFLOW_INVALID",
                    DstuErrorKind.VALIDATION,
                    "workflow graph is invalid",
                    mapOf("graphError" to compilation.error.name),
                ),
            )

            is WorkflowCompilation.Ready -> Unit
        }
        val encoded = codec.encode(frozen.graph).literal()
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_ENCODED_BYTES) invalid("graph")
        return PreparedDraft(frozen, encoded)
    }

    private fun freeze(draft: WorkflowDraft): WorkflowDraft {
        val nodes = draft.graph.nodes.map { node ->
            when (val action = node.action) {
                is WorkflowAction.Tool -> node.copy(
                    action = action.copy(arguments = Collections.unmodifiableMap(LinkedHashMap(action.arguments))),
                )

                is WorkflowAction.Extract -> node.copy(action = action.copy(operation = freezeExtraction(action.operation)))

                else -> node
            }
        }
        return draft.copy(
            graph = WorkflowGraph(
                Collections.unmodifiableList(nodes),
                Collections.unmodifiableList(ArrayList(draft.graph.edges)),
            ),
        )
    }

    private fun freezeExtraction(operation: WorkflowExtraction): WorkflowExtraction = when (operation) {
        is WorkflowExtraction.Concat -> operation.copy(values = Collections.unmodifiableList(ArrayList(operation.values)))
        else -> operation
    }

    private fun isWellFormedText(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val character = value[index]
            if (character == '\u0000') return false
            if (Character.isHighSurrogate(character)) {
                if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) return false
                index += 2
                continue
            }
            if (Character.isLowSurrogate(character)) return false
            index++
        }
        return true
    }

    private fun SqlOperations.requireRevision(id: String, expectedRevision: Long): Long {
        val current = query("SELECT revision FROM workflow_graphs WHERE id=?", listOf(text(id))) { it.long(0) }
            .singleOrNull() ?: notFound()
        if (current != expectedRevision) versionConflict()
        return current
    }

    private fun SqlReadOperations.readDefinitions(): List<WorkflowDefinition> = query(
        """SELECT id,name,description,graph_json,enabled,revision,created_at_ms,updated_at_ms
        FROM workflow_graphs ORDER BY updated_at_ms DESC,id ASC
        """.trimIndent(),
    ) { definitionRow(it) }

    private fun SqlReadOperations.readDefinition(id: String): WorkflowDefinition? = query(
        """SELECT id,name,description,graph_json,enabled,revision,created_at_ms,updated_at_ms
        FROM workflow_graphs WHERE id=?
        """.trimIndent(),
        listOf(text(id)),
    ) { definitionRow(it) }.singleOrNull()

    private fun definitionRow(row: SqlRow): WorkflowDefinition {
        val graph = codec.decode(JsonValue.parseObject(row.text(3), "workflow graph"))
        return WorkflowDefinition(
            id = row.text(0),
            revision = row.long(5),
            draft = WorkflowDraft(row.text(1), row.text(2), graph, row.long(4) == 1L),
            createdAt = Instant.ofEpochMilli(row.long(6)),
            updatedAt = Instant.ofEpochMilli(row.long(7)),
        )
    }

    private fun log(phase: String, id: String, result: String, startedNanos: Long) {
        logger.info(
            "workflow.store",
            JsonValue.obj(
                "owner" to JsonValue.text(OWNER),
                "phase" to JsonValue.text(phase),
                "result" to JsonValue.text(result),
                "workflowId" to JsonValue.text(id),
                "durationMs" to JsonValue.integer((System.nanoTime() - startedNanos) / 1_000_000L),
            ),
        )
    }

    private fun logFailure(phase: String, id: String, startedNanos: Long, failure: Throwable) {
        logger.error(
            "workflow.store",
            errorFromThrowable(failure),
            JsonValue.obj(
                "owner" to JsonValue.text(OWNER),
                "phase" to JsonValue.text(phase),
                "result" to JsonValue.text("failed"),
                "workflowId" to JsonValue.text(id),
                "durationMs" to JsonValue.integer((System.nanoTime() - startedNanos) / 1_000_000L),
            ),
        )
    }

    private fun text(value: String): SqlValue = SqlValue.Text(value)

    private fun invalid(field: String): Nothing = throw DstuException(
        DstuError("WORKFLOW_INVALID", DstuErrorKind.VALIDATION, "workflow draft is invalid", mapOf("field" to field)),
    )

    private fun notFound(): Nothing = throw DstuException(
        DstuError.notFound("WORKFLOW_NOT_FOUND", "workflow not found"),
    )

    private fun versionConflict(): Nothing = throw DstuException(
        DstuError.conflict("WORKFLOW_VERSION_CONFLICT", "workflow revision does not match"),
    )

    private fun nextRevision(current: Long): Long = Math.addExact(current, 1L)

    private data class PreparedDraft(val draft: WorkflowDraft, val graphJson: String)

    private companion object {
        const val OWNER = "workflow.data"
        const val MAX_NAME_CODE_POINTS = 100
        const val MAX_DESCRIPTION_CODE_POINTS = 4_000
        const val MAX_ENCODED_BYTES = 256 * 1024
    }
}
