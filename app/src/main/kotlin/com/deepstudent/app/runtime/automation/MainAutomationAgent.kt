package com.deepstudent.app.runtime.automation

import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationOperations
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatRunBudget
import com.deepstudent.features.chat.api.ChatTreeLimits
import com.deepstudent.services.runtime.api.RuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Where an automation turn gets its conversation. Named reuses one automation-owned session; isolated starts a new one. */
enum class AutomationAgentMode { NAMED, ISOLATED }

/** Whether [MainAutomationAgent.run] durably reached a terminal chat outcome for this task. */
enum class AutomationChatOutcome { COMPLETED, CANCELLED, FAILED }

enum class AutomationAgentStatus { SUCCEEDED, FAILED, CANCELLED }

/** Narrow App-side request; the scheduler owner maps its own types onto this. Nothing here is trusted input. */
data class AutomationAgentRequest(
    val automationId: String,
    val runId: String,
    val attempt: Int,
    val mode: AutomationAgentMode,
    val prompt: String,
    val model: ChatGenerationModel,
    val timeoutSeconds: Long,
    val nodeId: String? = null,
) {
    override fun toString(): String =
        "AutomationAgentRequest(automationId=$automationId, runId=$runId, attempt=$attempt, mode=$mode, nodeId=$nodeId)"
}

data class AutomationAgentResult(
    val status: AutomationAgentStatus,
    val sessionId: String,
    val summary: String,
    val code: String? = null,
    val taskId: String? = null,
    val chatOutcome: AutomationChatOutcome? = null,
) {
    override fun toString(): String = "AutomationAgentResult(status=$status, sessionId=$sessionId, code=$code, taskId=$taskId)"
}

internal object AutomationSessions {
    const val PREFIX = "agent_android_automation_"

    fun isAutomationSession(sessionId: String): Boolean = sessionId.startsWith(PREFIX)

    fun sessionId(input: AutomationAgentRequest): String = when (input.mode) {
        AutomationAgentMode.NAMED -> PREFIX + Digests.sha256HexUtf8("owner\u0000${input.automationId}")

        AutomationAgentMode.ISOLATED -> PREFIX + Digests.sha256HexUtf8(
            "${input.automationId}\u0000${input.runId}\u0000${input.attempt}\u0000${input.nodeId.orEmpty()}",
        )
    }
}

/**
 * One automation turn on the production chat runtime. It never creates a second pathway: submit/observe/cancel are the
 * real `ChatGenerationOperations`, so approvals, provider configuration and persistence stay in their owners.
 */
internal class MainAutomationAgent(private val operations: ChatGenerationOperations) {
    suspend fun run(input: AutomationAgentRequest): AutomationAgentResult {
        val sessionId = AutomationSessions.sessionId(input)
        if (input.timeoutSeconds <= 0) return result(AutomationAgentStatus.FAILED, sessionId, "WORKFLOW_AGENT_INVALID")
        // The caller already left before submitting: nothing durable exists to hand back.
        currentCoroutineContext().ensureActive()
        // Only the submit boundary itself is non-cancellable, so a handoff cancellation cannot drop an
        // accepted task's handle. The network turn after this point stays cancellable.
        val handle = try {
            withContext(NonCancellable) { operations.submit(request(input, sessionId)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return result(AutomationAgentStatus.FAILED, sessionId, "WORKFLOW_AGENT_SUBMIT_FAILED")
        }
        if (!currentCoroutineContext().isActive) {
            // The chat task is durable now but the caller is gone: cancel and bound-wait before the parent
            // cancellation propagates, so no accepted turn is left running unowned.
            awaitTerminalAfterCancel(handle.taskId)
            throw CancellationException("automation caller cancelled during chat submit handoff")
        }
        return try {
            settle(input, sessionId, handle.taskId)
        } catch (cancelled: CancellationException) {
            // The chat task runs under its own supervisor, not this coroutine; the owner's cancellation must be
            // forwarded explicitly and settled before the parent cancellation propagates unchanged.
            withContext(NonCancellable) {
                awaitTerminalAfterCancel(handle.taskId)
            }
            throw cancelled
        }
    }

    private suspend fun settle(input: AutomationAgentRequest, sessionId: String, taskId: TaskId): AutomationAgentResult = coroutineScope {
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            operations.observe(taskId).first { it.state.terminal }
        }
        val snapshot = withTimeoutOrNull(input.timeoutSeconds.coerceAtMost(MAX_TIMEOUT_SECONDS) * 1_000L) {
            pending.await()
        }
        if (snapshot != null) {
            completed(input, sessionId, taskId, snapshot.state, snapshot.response?.blocks.orEmpty())
        } else {
            pending.cancel()
            awaitTerminalAfterCancel(taskId)
            result(AutomationAgentStatus.FAILED, sessionId, "WORKFLOW_AGENT_TIMEOUT", taskId.value)
        }
    }
    private suspend fun awaitTerminalAfterCancel(taskId: TaskId) = withContext(NonCancellable) {
        runCatching { operations.cancel(taskId) }
        withTimeoutOrNull(CANCEL_WAIT_MILLIS) {
            runCatching { operations.observe(taskId).first { it.state.terminal } }
        }
        Unit
    }

    private fun completed(
        input: AutomationAgentRequest,
        sessionId: String,
        taskId: TaskId,
        state: RuntimeState,
        blocks: List<com.deepstudent.features.chat.api.ChatBlock>,
    ): AutomationAgentResult = when (state) {
        RuntimeState.COMPLETED -> {
            val text = blocks.filter { it.type == "content" }.joinToString("") { it.details.content.orEmpty() }.trim()
            if (text.isEmpty()) {
                result(AutomationAgentStatus.FAILED, sessionId, "WORKFLOW_AGENT_EMPTY", taskId.value)
            } else {
                result(
                    AutomationAgentStatus.SUCCEEDED,
                    sessionId,
                    null,
                    taskId.value,
                    summary = text.take(MAX_SUMMARY_CHARS),
                    chatOutcome = AutomationChatOutcome.COMPLETED,
                )
            }
        }

        RuntimeState.CANCELLED -> result(
            AutomationAgentStatus.CANCELLED,
            sessionId,
            "WORKFLOW_AGENT_CANCELLED",
            taskId.value,
            chatOutcome = AutomationChatOutcome.CANCELLED,
        )

        else -> result(AutomationAgentStatus.FAILED, sessionId, "WORKFLOW_AGENT_" + state.name, taskId.value)
    }

    private fun request(input: AutomationAgentRequest, sessionId: String): ChatGenerationRequest = ChatGenerationRequest(
        requestId = "req_" + Digests.sha256HexUtf8("$sessionId\u0000${input.runId}\u0000${input.attempt}"),
        sessionId = sessionId,
        revision = null,
        intent = ChatGenerationIntent.Send(input.prompt),
        models = listOf(model(input)),
        attachments = null,
    )

    private fun model(input: AutomationAgentRequest): ChatGenerationModel {
        val budget = ChatRunBudget(
            rootId = "sess_" + Digests.sha256HexUtf8("budget\u0000${input.automationId}\u0000${input.runId}"),
            maxRounds = MAX_ROUNDS,
            treeLimits = ChatTreeLimits(
                maxToolCalls = MAX_TOOL_CALLS,
                maxTokens = MAX_TOKENS,
                maxWallClockSecs = input.timeoutSeconds.toULong(),
            ),
        )
        return ChatGenerationModel(
            modelId = input.model.modelId,
            configId = input.model.configId,
            route = input.model.route,
            budget = budget,
            confirmation = input.model.confirmation,
        )
    }

    private fun result(
        status: AutomationAgentStatus,
        sessionId: String,
        code: String?,
        taskId: String? = null,
        summary: String = "",
        chatOutcome: AutomationChatOutcome? = null,
    ) = AutomationAgentResult(status, sessionId, summary, code, taskId, chatOutcome)

    private companion object {
        const val MAX_TIMEOUT_SECONDS = 900L
        const val CANCEL_WAIT_MILLIS = 10_000L
        const val MAX_SUMMARY_CHARS = 240
        const val MAX_ROUNDS = 4L
        const val MAX_TOOL_CALLS = 8uL
        const val MAX_TOKENS = 200_000uL
    }
}
