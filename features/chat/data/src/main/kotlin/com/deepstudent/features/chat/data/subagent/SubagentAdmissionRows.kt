package com.deepstudent.features.chat.data.subagent

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatRunBudgetPayload
import com.deepstudent.features.chat.api.putUnsigned
import com.deepstudent.features.chat.api.subagent.SubagentDenial
import com.deepstudent.features.chat.api.subagent.SubagentLimits
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentRejected
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentRun
import com.deepstudent.features.chat.backend.subagent.SubagentAdmission
import com.deepstudent.features.chat.data.integer
import com.deepstudent.features.chat.data.text
import com.deepstudent.platform.database.SqlOperations
import com.deepstudent.platform.database.SqlReadOperations
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal fun SqlOperations.admitSubagents(parent: SubagentParent, requests: List<SubagentRequest>, now: Instant): List<SubagentAdmission> {
    validateBatch(parent, requests)
    val binding = parent.bindingJson()
    val stored = loadBinding(parent, binding)
    val initial = stored ?: StoredBinding(now, parent.effectiveDeadline(now), ReservedSubagentBudget())
    val admissions = requests.map { plan(parent, it, initial.deadline) }
    val newWork = admissions.zip(requests).filter { (admission, _) -> admission.inserted }
    if (newWork.isEmpty()) return admissions
    val reserved = reserveBatch(parent, newWork.map { it.second }, initial, now)
    if (stored == null) insertBinding(parent, binding, initial.deadline, now, reserved) else updateReservation(parent, reserved)
    newWork.forEach { (admission, request) -> insertSubagent(parent, admission.run, request, now) }
    return admissions
}

private fun SqlReadOperations.validateBatch(parent: SubagentParent, requests: List<SubagentRequest>) {
    if (!ownsWorkspace(parent.owner)) throw SubagentRejected(SubagentDenial.PARENT)
    if (parent.depth == SubagentLimits.MAX_DEPTH) throw SubagentRejected(SubagentDenial.DEPTH)
    if (requests.size !in 1..SubagentLimits.MAX_ACTIVE_CHILDREN || requests.distinctBy { it.key }.size != requests.size) {
        throw SubagentRejected(SubagentDenial.BATCH)
    }
}

private fun SqlReadOperations.reserveBatch(
    parent: SubagentParent,
    requests: List<SubagentRequest>,
    initial: StoredBinding,
    now: Instant,
): ReservedSubagentBudget {
    if (activeInWorkspace(parent.owner.workspaceId) + requests.size > SubagentLimits.MAX_ACTIVE_CHILDREN) {
        throw SubagentRejected(SubagentDenial.CAPACITY)
    }
    if (!initial.deadline.isAfter(now)) throw SubagentRejected(SubagentDenial.TIME)
    return requests.fold(initial.reserved) { used, request -> used.reserve(parent.budget, request.quota, initial.admittedAt, now) }
}

private fun SqlReadOperations.loadBinding(parent: SubagentParent, binding: String): StoredBinding? = query(
    """SELECT workspace_id,parent_session,binding_json,admitted_at,deadline,reserved_rounds,reserved_tokens,reserved_tools
       FROM __android_subagent_parents WHERE parent_task=? AND generation=?""",
    parent.owner.taskArgs(),
) {
    if (it.text(0) != parent.owner.workspaceId || it.text(1) != parent.owner.sessionId) throw SubagentRejected(SubagentDenial.PARENT)
    if (it.text(2) != binding) throw SubagentRejected(SubagentDenial.CONFLICT)
    StoredBinding(
        Instant.parse(it.text(3)),
        Instant.parse(it.text(4)),
        ReservedSubagentBudget(it.long(5), it.text(6).toULong(), it.text(7).toULong()),
    )
}.singleOrNull()

private fun SqlReadOperations.plan(parent: SubagentParent, request: SubagentRequest, deadline: Instant): SubagentAdmission {
    val existing = query(
        "SELECT run_id,task_id,agent_session_id,request_json FROM __android_subagent_runs WHERE parent_task=? AND generation=? AND request_key=?",
        parent.owner.taskArgs() + text(request.key),
    ) {
        if (it.text(3) != request.specJson()) throw SubagentRejected(SubagentDenial.CONFLICT)
        SubagentRun(it.text(0), TaskId.parse(it.text(1)), it.text(2), request.key)
    }.singleOrNull()
    if (existing != null) return SubagentAdmission(existing, deadline, inserted = false)
    val uuid = UUID.randomUUID().toString()
    val run = SubagentRun("run_$uuid", TaskId.parse("task_$uuid"), "subagent_s322_$uuid", request.key)
    return SubagentAdmission(run, deadline, inserted = true)
}

private fun SqlOperations.insertBinding(
    parent: SubagentParent,
    binding: String,
    deadline: Instant,
    now: Instant,
    reserved: ReservedSubagentBudget,
) = execute(
    """INSERT INTO __android_subagent_parents(parent_task,generation,workspace_id,parent_session,binding_json,correlation_id,
       admitted_at,deadline,reserved_rounds,reserved_tokens,reserved_tools) VALUES (?,?,?,?,?,?,?,?,?,?,?)""",
    parent.owner.ownerArgs() + listOf(text(binding), text(parent.correlationId?.value), text(now.toString()), text(deadline.toString())) +
        reserved.args(),
)

private fun SqlOperations.updateReservation(parent: SubagentParent, reserved: ReservedSubagentBudget) {
    execute(
        "UPDATE __android_subagent_parents SET reserved_rounds=?,reserved_tokens=?,reserved_tools=? WHERE parent_task=? AND generation=?",
        reserved.args() + parent.owner.taskArgs(),
    )
    requireChanged()
}

private fun SqlOperations.insertSubagent(parent: SubagentParent, run: SubagentRun, request: SubagentRequest, now: Instant) {
    execute(
        """INSERT INTO subagent_task(id,workspace_id,agent_session_id,status,task_content,initial_task,last_active_at,created_at)
           VALUES (?,?,?,'pending',?,?,?,?)""",
        listOf(
            run.taskId.value,
            parent.owner.workspaceId,
            run.agentSessionId,
            request.description,
            request.description,
            now.toString(),
            now.toString(),
        ).map(::text),
    )
    execute(
        """INSERT INTO __android_subagent_runs(parent_task,generation,run_id,task_id,agent_session_id,request_key,request_json,state)
           VALUES (?,?,?,?,?,?,?,'pending')""",
        parent.owner.taskArgs() + listOf(run.runId, run.taskId.value, run.agentSessionId, run.requestKey, request.specJson()).map(::text),
    )
}

private fun SubagentParent.bindingJson() = JsonValue.Object.Builder().put("depth", depth).put("deadline", deadline.toString())
    .put(
        "budget",
        ChatRunBudgetPayload.encode(budget),
    ).putIfNotNull("correlation_id", correlationId?.value?.let(JsonValue::Text)).build().literal()

private fun SubagentRequest.specJson() = JsonValue.Object.Builder().put("kind", kind.name).put("description", description)
    .putUnsigned("tokens", quota.tokens).put("tool_calls", quota.toolCalls).put("timeout_ms", quota.timeoutMillis).build().literal()

private fun SubagentParent.effectiveDeadline(now: Instant): Instant {
    if (!deadline.isAfter(now)) return deadline
    val cap = budget.treeLimits.maxWallClockSecs
    return if (cap <= Duration.between(now, deadline).seconds.toULong()) now.plusSeconds(cap.toLong()) else deadline
}

private fun ReservedSubagentBudget.args() = listOf(integer(rounds), text(tokens.toString()), text(tools.toString()))

private data class StoredBinding(val admittedAt: Instant, val deadline: Instant, val reserved: ReservedSubagentBudget)
