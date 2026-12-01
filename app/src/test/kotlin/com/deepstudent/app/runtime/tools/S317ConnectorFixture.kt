package com.deepstudent.app.runtime.tools

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ConnectorDestination
import com.deepstudent.features.chat.api.ConnectorOperation
import com.deepstudent.features.chat.api.ConnectorOperationDraft
import com.deepstudent.features.chat.api.ConnectorPreviewJson
import com.deepstudent.features.chat.data.SqlConnectorOperationLedger
import com.deepstudent.platform.database.DatabaseFactory
import com.deepstudent.platform.database.MigrationSource
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.database.SqlValue
import com.deepstudent.services.runtime.api.RuntimeTaskHandler
import com.deepstudent.services.runtime.backend.RuntimeController
import com.deepstudent.services.tools.api.ToolBinding
import com.deepstudent.services.tools.api.ToolInvocation
import com.deepstudent.services.tools.api.ToolSession
import com.deepstudent.services.tools.api.ToolTarget
import com.deepstudent.services.tools.api.ToolTurnState
import java.io.File
import java.nio.file.Files
import java.time.Instant

/**
 * Test-only connector host over the real chat_v2 ledger. One write handle comes from the runtime
 * fixture; a second independent shared handle only reads committed columns. No provider exists.
 */
internal class S317ConnectorFixture(private val root: File = Files.createTempDirectory("s317-connector-").toFile()) : AutoCloseable {
    val base = S317CapabilityFixture(root)
    val ledger = SqlConnectorOperationLedger(base.chat)
    private val readDb: SqlDatabase = openChat(root)
    private val reader = SqlConnectorOperationLedger(readDb)
    val now: Instant = base.clock.now()
    val spec: ConnectorOperationDraft = ConnectorOperationDraft(
        operationId = OPERATION_ID,
        sessionId = SESSION_ID,
        destination = ConnectorDestination("google-work", "mail", "send", "acct-1", "f".repeat(64)),
        preview = ConnectorPreviewJson.parse(PREVIEW),
        expiresAtMs = now.toEpochMilli() + 3_600_000,
    )
    val binding = ToolBinding(ToolTarget.APP, APP_UID, RESOURCE, DURATION_MILLIS, OUTPUT_BYTES)

    fun tool(
        binding: ToolBinding = this.binding,
        effect: suspend (ConnectorOperation, String) -> com.deepstudent.features.chat.api.ConnectorOutcome.Committed,
    ): S317ConnectorTool = S317ConnectorTool(ledger, spec, binding, effect, base.clock)

    fun draft(): ConnectorOperation = ledger.draft(spec, now)

    fun read(): ConnectorOperation? = reader.read(spec.sessionId, spec.operationId)

    fun rawTimestamps(): Map<String, String?> = readDb.query(
        "SELECT confirmed_at,submitted_at,resolved_at,request_payload_hash FROM connector_operations WHERE operation_id = ?",
        listOf(SqlValue.Text(spec.operationId)),
    ) { row ->
        mapOf(
            "confirmed_at" to row.textOrNull(0),
            "submitted_at" to row.textOrNull(1),
            "resolved_at" to row.textOrNull(2),
            "request_payload_hash" to row.textOrNull(3),
        )
    }.single()

    fun rawColumns(): Map<String, String?> = readDb.query(
        "SELECT state,preview_sha256,preview_json,idempotency_key FROM connector_operations WHERE operation_id = ?",
        listOf(SqlValue.Text(spec.operationId)),
    ) { row ->
        mapOf(
            "state" to row.textOrNull(0),
            "preview_sha256" to row.textOrNull(1),
            "preview_json" to row.textOrNull(2),
            "idempotency_key" to row.textOrNull(3),
        )
    }.single()

    fun corruptPreview(): Unit = base.chat.transaction {
        execute(
            "UPDATE connector_operations SET preview_json = ? WHERE operation_id = ?",
            listOf(SqlValue.Text("{not-json"), SqlValue.Text(spec.operationId)),
        )
    }

    fun invocation(
        callId: String = "call-1",
        operationId: String = spec.operationId,
        previewSha256: String = spec.preview.sha256,
        idempotencyKey: String? = null,
        extraFields: Map<String, String> = emptyMap(),
    ): ToolInvocation {
        val builder = JsonValue.Object.Builder()
            .put("operation_id", operationId)
            .put("preview_sha256", previewSha256)
        if (idempotencyKey != null) builder.put("idempotency_key", idempotencyKey)
        for ((key, value) in extraFields) builder.put(key, JsonValue.text(value))
        return ToolInvocation(callId, S317ConnectorTool.NAME, builder.build())
    }

    fun session(context: com.deepstudent.services.runtime.api.RuntimeTaskContext, tool: S317ConnectorTool): ToolSession =
        ToolSession(tool.caller, S317CapabilityGate(base.broker, context), ToolTurnState())

    fun start(handler: RuntimeTaskHandler): RuntimeController = base.start(handler)

    suspend fun ticket() = base.ticket()

    suspend fun terminal(controller: RuntimeController) = base.terminal(controller)

    suspend fun auditCodes(task: com.deepstudent.services.runtime.api.RuntimeTaskGeneration) = base.auditCodes(task)

    suspend fun approvals(task: com.deepstudent.services.runtime.api.RuntimeTaskGeneration) = base.ledger.approvals(task, null, 20)

    override fun close() {
        readDb.close()
        base.close()
    }

    private companion object {
        const val OPERATION_ID = "connector-op-s317"
        const val SESSION_ID = "connector-session-s317"
        const val RESOURCE = "connector.s317-fixture"
        const val APP_UID = 10_123
        const val DURATION_MILLIS = 8_000L
        const val OUTPUT_BYTES = 65_536
        const val PREVIEW =
            """{"provider_id":"google-work","capability":"mail","action":"send",""" +
                """"recipients":["a@example.test"],"payload":{"z":"粤𠮷"}}"""

        fun openChat(root: File): SqlDatabase {
            val project = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
                .first { File(it, "config/schema/final-lock.json").isFile }
            return DatabaseFactory.openShared(
                File(root, "chat_v2.db"),
                SharedDatabase.CHAT_V2,
                MigrationSource { project.resolve(it).readBytes() },
            )
        }

        fun com.deepstudent.platform.database.SqlRow.textOrNull(index: Int): String? = if (isNull(index)) null else text(index)
    }
}
