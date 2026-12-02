package com.deepstudent.features.chat.api.subagent

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.services.runtime.api.RuntimeRecordKey
import com.deepstudent.services.runtime.api.RuntimeTaskGeneration
import java.time.Instant

/** Local, generation-scoped address, not an execution credential. */
data class SubagentOwner(val workspaceId: String, val sessionId: String, val task: RuntimeTaskGeneration) {
    init {
        RuntimeRecordKey.parse(workspaceId)
        RuntimeRecordKey.parse(sessionId)
    }
}

/** A stable allocation of the trusted host's remaining budget for this parent generation. */
data class SubagentParent(
    val owner: SubagentOwner,
    val depth: Int,
    val budget: ChatRunBudget,
    val deadline: Instant,
    val correlationId: CorrelationId? = null,
) {
    init {
        require(depth in 0..SubagentLimits.MAX_DEPTH) { "invalid parent depth" }
    }
}

object SubagentLimits {
    const val MAX_DEPTH = 3
    const val MAX_PARALLEL = 4
    const val MAX_ACTIVE_CHILDREN = 9
    const val MAX_WORKER_MILLIS = 600_000L
    const val MAX_SUMMARY_CODE_POINTS = 4_000
}

enum class SubagentTask { ANSWER_A, FAIL, WAIT, MODEL }

data class SubagentQuota(val tokens: ULong, val toolCalls: Int, val timeoutMillis: Long) {
    init {
        require(tokens > 0uL && toolCalls >= 0 && timeoutMillis > 0) { "invalid child quota" }
    }
}

data class SubagentRequest(val key: String, val kind: SubagentTask, val description: String, val quota: SubagentQuota) {
    init {
        RuntimeRecordKey.parse(key)
        requireValidDescription(description)
    }
}

data class SubagentRun(val runId: String, val taskId: TaskId, val agentSessionId: String, val requestKey: String)

/** Only the validated work description and local identity/allowance are given to the worker. */
data class SubagentWork(val run: SubagentRun, val kind: SubagentTask, val depth: Int, val quota: SubagentQuota, val description: String) {
    init {
        requireValidDescription(description)
    }

    override fun toString() = "SubagentWork(runId=${run.runId}, kind=$kind, depth=$depth, quota=$quota, description=redacted)"
}

private fun requireValidDescription(description: String) {
    require(
        description.length <= 8_000 && description.isNotBlank() && '\u0000' !in description &&
            description.codePointCount(0, description.length) <= 4_000,
    ) { "invalid subagent task description" }
}

fun interface SubagentWorker {
    suspend fun run(work: SubagentWork): String
}

enum class SubagentStatus(val wire: String) {
    PENDING("pending"),
    RUNNING("running"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    UNKNOWN("unknown"),
}

data class SubagentResult(val run: SubagentRun, val status: SubagentStatus, val message: String?, val envelope: JsonValue.Object?)

/** Results are returned in run ID order, starting strictly after the optional cursor. */
data class SubagentQuery(val owner: SubagentOwner, val afterRunId: String? = null, val limit: Int = 20) {
    init {
        afterRunId?.let(RuntimeRecordKey::parse)
        require(limit in 1..100) { "invalid subagent page size" }
    }
}

enum class SubagentDelivery { DELIVERED, ALREADY_DELIVERED, NOT_READY, REJECTED }

enum class SubagentDenial { PARENT, DEPTH, BATCH, CONFLICT, CAPACITY, ROUNDS, TOKENS, TOOL_CALLS, TIME, COST }

class SubagentRejected(val reason: SubagentDenial) : IllegalStateException("subagent admission rejected: ${reason.name}")
