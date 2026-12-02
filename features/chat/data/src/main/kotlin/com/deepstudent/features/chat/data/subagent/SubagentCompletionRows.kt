package com.deepstudent.features.chat.data.subagent

import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentQuery
import com.deepstudent.features.chat.api.subagent.SubagentResult
import com.deepstudent.features.chat.api.subagent.SubagentStatus
import com.deepstudent.features.chat.backend.subagent.SubagentOutcome
import com.deepstudent.features.chat.data.integer
import com.deepstudent.features.chat.data.text
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import com.deepstudent.platform.database.SqlRow
import java.time.Instant

/** Both this transition and its frozen payload are committed by the enclosing write transaction. */
internal fun SqlOperations.completeSubagent(owner: SubagentOwner, row: OwnedSubagent, outcome: SubagentOutcome, at: Instant): Boolean {
    if (!outcome.accepts(row.status)) return false
    val status = outcome.status()
    val summary = outcome.summary()
    val payload = completionEnvelope(owner, row, status, summary, at)
    transitionSubagent(owner, row, status, at, completedAt = at, summary = summary)
    execute(
        """INSERT INTO completion_outbox(delivery_id,task_id,run_id,workspace_id,agent_session_id,target_session_id,
           target_generation,payload_json,state,created_at) VALUES (?,?,?,?,?,?,?,?,'pending',?)""",
        listOf(
            "delivery_${row.run.runId}", row.run.taskId.value, row.run.runId, owner.workspaceId, row.run.agentSessionId,
            owner.sessionId, row.correlationId, payload.literal(), at.toString(),
        ).map(::text),
    )
    return true
}

private fun completionEnvelope(owner: SubagentOwner, row: OwnedSubagent, status: SubagentStatus, summary: String, at: Instant) =
    JsonValue.Object.Builder().put("type", "agent_completion")
        .put("workspace_id", owner.workspaceId).put("agent_session_id", row.run.agentSessionId)
        .put("parent_session_id", owner.sessionId).put("task_id", row.run.taskId.value).put("run_id", row.run.runId)
        .putIfNotNull("correlation_id", row.correlationId?.let(JsonValue::Text)).put("status", status.wire)
        .put(if (status == SubagentStatus.COMPLETED) "final_output" else "error", summary)
        .put("completed_at", at.toString()).build()

private fun SubagentOutcome.accepts(previous: SubagentStatus): Boolean = when (this) {
    is SubagentOutcome.Completed -> previous == SubagentStatus.RUNNING
    is SubagentOutcome.Failure, SubagentOutcome.Cancelled -> previous == SubagentStatus.RUNNING || previous == SubagentStatus.PENDING
}

private fun SubagentOutcome.status() = when (this) {
    is SubagentOutcome.Completed -> SubagentStatus.COMPLETED
    is SubagentOutcome.Failure -> SubagentStatus.FAILED
    SubagentOutcome.Cancelled -> SubagentStatus.CANCELLED
}

private fun SubagentOutcome.summary() = when (this) {
    is SubagentOutcome.Completed -> output.boundedSummary()
    is SubagentOutcome.Failure -> code
    SubagentOutcome.Cancelled -> "parent_cancelled"
}

private fun String.boundedSummary(): String {
    val limit = SubagentLimits.MAX_SUMMARY_CODE_POINTS
    return if (codePointCount(0, length) <= limit) this else substring(0, offsetByCodePoints(0, limit))
}

internal fun SqlReadOperations.subagentResult(owner: SubagentOwner, runId: String): SubagentResult? = query(
    "SELECT $SUBAGENT_COLUMNS,coalesce(i.payload_json,o.payload_json) $SUBAGENT_FROM $RECEIPT_JOIN $OUTBOX_JOIN WHERE $SUBAGENT_OWNER AND r.run_id=?",
    owner.ownerArgs() + text(runId),
    SqlRow::readResult,
).singleOrNull()

internal fun SqlReadOperations.subagentResults(request: SubagentQuery, deliveredOnly: Boolean): List<SubagentResult> {
    val projection = if (deliveredOnly) {
        ",i.payload_json $SUBAGENT_FROM JOIN __android_subagent_receipts i ON i.run_id=r.run_id"
    } else {
        ",coalesce(i.payload_json,o.payload_json) $SUBAGENT_FROM $RECEIPT_JOIN $OUTBOX_JOIN"
    }
    return query(
        "SELECT $SUBAGENT_COLUMNS$projection WHERE $SUBAGENT_OWNER AND r.run_id>? ORDER BY r.run_id LIMIT ?",
        request.owner.ownerArgs() + listOf(text(request.afterRunId ?: ""), integer(request.limit.toLong())),
        SqlRow::readResult,
    )
}

internal fun SqlOperations.consumeSubagent(owner: SubagentOwner, runId: String, at: Instant): SubagentDelivery {
    val row = ownedRun(owner, runId) ?: return SubagentDelivery.REJECTED
    if (row.status !in deliverable) return SubagentDelivery.NOT_READY
    if (query("SELECT 1 FROM __android_subagent_receipts WHERE run_id=?", listOf(text(runId))) { true }.isNotEmpty()) {
        return SubagentDelivery.ALREADY_DELIVERED
    }
    val payload = query(
        "SELECT o.payload_json $SUBAGENT_FROM $OUTBOX_JOIN WHERE $SUBAGENT_OWNER AND r.run_id=? AND o.state='pending'",
        owner.ownerArgs() + text(runId),
    ) { it.text(0) }.singleOrNull() ?: return SubagentDelivery.NOT_READY
    execute(
        "INSERT INTO __android_subagent_receipts(run_id,payload_json,delivered_at) VALUES (?,?,?)",
        listOf(runId, payload, at.toString()).map(::text),
    )
    execute(
        "UPDATE completion_outbox SET state='delivered',attempt_count=attempt_count+1,delivered_at=? WHERE run_id=? AND state='pending'",
        listOf(at.toString(), runId).map(::text),
    )
    requireChanged()
    return SubagentDelivery.DELIVERED
}

private val deliverable = setOf(SubagentStatus.COMPLETED, SubagentStatus.FAILED, SubagentStatus.CANCELLED)

private fun SqlRow.readResult(): SubagentResult {
    val row = readSubagent()
    val envelope = if (row.status in deliverable && !isNull(6)) JsonValue.parseObject(text(6)) else null
    val message = (envelope?.get("final_output") as? JsonValue.Text)?.value ?: (envelope?.get("error") as? JsonValue.Text)?.value
    return SubagentResult(row.run, row.status, if (row.status == SubagentStatus.UNKNOWN) "worker_interrupted" else message, envelope)
}

private const val RECEIPT_JOIN = "LEFT JOIN __android_subagent_receipts i ON i.run_id=r.run_id"
private const val OUTBOX_JOIN = """LEFT JOIN completion_outbox o ON o.run_id=r.run_id AND o.task_id=r.task_id
    AND o.workspace_id=p.workspace_id AND o.agent_session_id=r.agent_session_id AND o.target_session_id=p.parent_session
    AND o.target_generation IS p.correlation_id"""
