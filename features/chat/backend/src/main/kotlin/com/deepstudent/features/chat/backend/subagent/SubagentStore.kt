package com.deepstudent.features.chat.backend.subagent

import com.deepstudent.features.chat.api.subagent.SubagentDelivery
import com.deepstudent.features.chat.api.subagent.SubagentOwner
import com.deepstudent.features.chat.api.subagent.SubagentParent
import com.deepstudent.features.chat.api.subagent.SubagentQuery
import com.deepstudent.features.chat.api.subagent.SubagentRequest
import com.deepstudent.features.chat.api.subagent.SubagentResult
import com.deepstudent.features.chat.api.subagent.SubagentRun
import java.time.Instant

/** Durable local authority. Only rows with a local admission can be started or delivered. */
interface SubagentStore {
    fun admit(parent: SubagentParent, requests: List<SubagentRequest>, now: Instant): List<SubagentAdmission>
    fun start(owner: SubagentOwner, runId: String, now: Instant): SubagentStart
    fun finish(
        owner: SubagentOwner,
        runId: String,
        outcome: SubagentOutcome,
        now: Instant,
        parentActive: () -> Boolean = { true },
    ): Boolean
    fun cancel(owner: SubagentOwner, runIds: List<String>, now: Instant): List<String>
    fun recoverInterrupted(owner: SubagentOwner, now: Instant): Int
    fun result(owner: SubagentOwner, runId: String): SubagentResult?
    fun results(query: SubagentQuery): List<SubagentResult>
    fun inbox(query: SubagentQuery): List<SubagentResult>
    fun deliver(owner: SubagentOwner, runId: String, now: Instant): SubagentDelivery
}

data class SubagentAdmission(val run: SubagentRun, val deadline: Instant, val inserted: Boolean)

enum class SubagentStart { STARTED, AT_CAPACITY, CLOSED }

sealed interface SubagentOutcome {
    data class Completed(val output: String) : SubagentOutcome
    enum class Failure(val code: String) : SubagentOutcome { WORKER("worker_failed"), TIMEOUT("worker_timeout") }
    data object Cancelled : SubagentOutcome
}
