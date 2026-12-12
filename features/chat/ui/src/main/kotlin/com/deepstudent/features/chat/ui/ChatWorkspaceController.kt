package com.deepstudent.features.chat.ui

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.logging.NoopLogger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatConversation
import com.deepstudent.features.chat.api.ChatConversationPorts
import com.deepstudent.features.chat.api.ChatGenerationIntent
import com.deepstudent.features.chat.api.ChatGenerationModel
import com.deepstudent.features.chat.api.ChatGenerationRequest
import com.deepstudent.features.chat.api.ChatGenerationSnapshot
import com.deepstudent.features.chat.api.ChatMessageTarget
import com.deepstudent.features.chat.api.ChatPanelDrafts
import com.deepstudent.features.chat.api.ChatSessionListPort
import com.deepstudent.features.chat.api.DraftAttachmentReference
import com.deepstudent.services.runtime.api.CapabilityAddress
import com.deepstudent.services.runtime.api.CapabilityApprovals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** Fixed, body-free UI error codes. */
object ChatUiErrors {
    const val SESSIONS = "CHAT_UI_SESSIONS_FAILED"
    const val OPEN = "CHAT_UI_OPEN_FAILED"
    const val SEND = "CHAT_UI_SEND_FAILED"
    const val MUTATION = "CHAT_UI_MUTATION_FAILED"
    const val APPROVAL = "CHAT_UI_APPROVAL_FAILED"
    const val CANCEL = "CHAT_UI_CANCEL_FAILED"
}

/**
 * Compose-free chat state domain. It owns only typed ports, never a database, network or graph,
 * and every command reports a fixed error code instead of a message body.
 */
class ChatWorkspaceController(
    private val ports: ChatConversationPorts,
    private val sessions: ChatSessionListPort? = null,
    private val approvals: CapabilityApprovals? = null,
    private val drafts: ChatPanelDrafts? = null,
    private val logger: Logger = NoopLogger,
    private val ids: () -> String = { UUID.randomUUID().toString().replace("-", "") },
) {
    private val mutable = MutableStateFlow(ChatWorkspaceState())
    val state: StateFlow<ChatWorkspaceState> = mutable.asStateFlow()
    val contributions = ChatContributionHost()
    private var conversation: ChatConversation? = null

    fun toggleSessions() = update { it.copy(list = it.list.copy(collapsed = !it.list.collapsed)) }

    fun updatePrompt(prompt: String) = update { it.copy(composer = it.composer.copy(prompt = prompt)) }

    fun newTarget(): ChatModelTarget = ChatModelTarget(ChatVendorDraft(), ChatProfileDraft(configId = "cfg_${ids().take(32)}"))

    fun ensureTarget() = update { current ->
        if (current.composer.targets.isNotEmpty()) {
            current
        } else {
            current.copy(composer = current.composer.copy(targets = listOf(newTarget())))
        }
    }

    fun beginEdit(message: ChatVisibleMessage) = update {
        it.copy(composer = it.composer.copy(prompt = message.blocks.firstOrNull()?.text.orEmpty(), editingMessageId = message.id))
    }

    fun updateTarget(index: Int, target: ChatModelTarget) = update { current ->
        val targets = current.composer.targets.toMutableList()
        if (index in targets.indices) targets[index] = target
        current.copy(composer = current.composer.copy(targets = targets))
    }

    fun addTarget(target: ChatModelTarget) = update { current ->
        if (current.composer.targets.size >= MAX_TARGETS) {
            current
        } else {
            current.copy(composer = current.composer.copy(targets = current.composer.targets + target))
        }
    }

    fun removeTarget(index: Int) = update { current ->
        val targets = current.composer.targets.toMutableList()
        if (targets.size <= 1 || index !in targets.indices) {
            current
        } else {
            current.copy(composer = current.composer.copy(targets = targets - targets[index]))
        }
    }

    fun removeAttachment(reference: DraftAttachmentReference) = update { current ->
        current.copy(composer = current.composer.copy(attachments = current.composer.attachments - reference))
    }

    /** Starts an uncommitted session; the first send writes the row through the existing use case. */
    fun startDraftSession() {
        conversation = null
        update {
            it.copy(
                conversation = ChatConversationState(sessionId = "sess_${ids().take(32)}"),
                composer = it.composer.copy(prompt = ""),
                errorCode = null,
            )
        }
    }

    suspend fun refreshSessions(cursor: String? = null) {
        val port = sessions ?: return
        update { it.copy(list = it.list.copy(loading = true)) }
        try {
            val page = port.list(cursor = cursor)
            update {
                val merged = if (cursor == null) page.sessions else (it.list.sessions + page.sessions).distinctBy { row -> row.sessionId }
                it.copy(list = it.list.copy(sessions = merged, nextCursor = page.nextCursor, loading = false), errorCode = null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            update { it.copy(list = it.list.copy(loading = false), errorCode = ChatUiErrors.SESSIONS) }
            chatUiTrace(logger, "sessions", "rejected", System.nanoTime(), null)
        }
    }

    suspend fun openSession(sessionId: String) = command(ChatUiErrors.OPEN, "open") {
        val view = ports.history.snapshot(sessionId) ?: error("chat session not found")
        conversation = view.conversation
        val readOnly = ChatConversationProjection.readOnly(view.conversation)
        update {
            it.copy(
                conversation = ChatConversationState(
                    sessionId = sessionId,
                    revision = view.revision,
                    readOnly = readOnly,
                    messages = ChatConversationProjection.project(view.conversation, readOnly),
                    taskId = it.conversation.taskId.takeIf { _ -> it.conversation.sessionId == sessionId },
                    running = false,
                ),
                errorCode = null,
            )
        }
    }

    suspend fun reloadDraft() {
        val stored = runCatching { drafts?.load() }.getOrNull() ?: return
        update {
            it.copy(
                composer = it.composer.copy(
                    attachments = stored.attachments,
                    images = stored.images,
                    audio = stored.audio,
                ),
            )
        }
    }

    suspend fun send() {
        val current = state.value
        val sessionId = current.conversation.sessionId ?: return fail(ChatUiErrors.SEND, "send")
        val models = current.composer.targets.mapNotNull { ChatModelRoutes.generationModel(it, sessionId) }
        if (current.composer.prompt.isBlank() || models.size != current.composer.targets.size || models.isEmpty()) {
            return fail(ChatUiErrors.SEND, "send")
        }
        val editing = current.composer.editingMessageId
        if (editing != null) {
            edit(editing, current.composer.prompt)
            update { it.copy(composer = it.composer.copy(prompt = "", editingMessageId = null)) }
            return
        }
        command(ChatUiErrors.SEND, "send") {
            val request = ChatGenerationRequest(
                ids().take(64),
                sessionId,
                null,
                ChatGenerationIntent.Send(current.composer.prompt),
                models,
                chatAttachments(current.composer),
            )
            val handle = ports.generation.submit(request)
            clearSubmittedDraft(drafts, current.composer.prompt)
            update {
                it.copy(
                    conversation = it.conversation.copy(taskId = handle.taskId, running = true, terminal = null),
                    composer = it.composer.copy(prompt = ""),
                    errorCode = null,
                )
            }
        }
    }

    suspend fun observe(taskId: TaskId) {
        ports.generation.observe(taskId).collect { snapshot -> apply(taskId, snapshot) }
    }

    suspend fun observeApprovals(taskId: TaskId?) {
        val port = approvals ?: return
        port.pending().collect { tickets ->
            val mine = tickets.filter { it.address.task.taskId == taskId }
            update { it.copy(approvals = it.approvals.copy(tickets = mine)) }
        }
    }

    suspend fun decide(address: CapabilityAddress, allow: Boolean) {
        val port = approvals ?: return fail(ChatUiErrors.APPROVAL, "approval")
        val decided = command(ChatUiErrors.APPROVAL, "approval") { port.decide(address, allow) }
        update {
            it.copy(
                approvals = it.approvals.copy(
                    tickets = it.approvals.tickets.filterNot { ticket -> ticket.address == address },
                    feedbackCode = if (decided == true) null else ChatUiErrors.APPROVAL,
                ),
            )
        }
    }

    suspend fun cancel() {
        val taskId = state.value.conversation.taskId ?: return
        command(ChatUiErrors.CANCEL, "cancel") { ports.generation.cancel(taskId) }
    }

    suspend fun cancelVariant(variantId: String) {
        val current = state.value
        val taskId = current.conversation.taskId ?: return
        val sessionId = current.conversation.sessionId ?: return
        command(ChatUiErrors.CANCEL, "cancel-variant") { ports.generation.cancelVariant(taskId, sessionId, variantId) }
    }

    suspend fun selectVariant(messageId: String, variantId: String) = mutate(messageId, "select") {
        ports.history.selectVariant(it, variantId)
    }

    suspend fun deleteVariant(messageId: String, variantId: String) = mutate(messageId, "delete") {
        ports.history.deleteVariant(it, variantId)
    }

    suspend fun branch(messageId: String) {
        val current = state.value
        val sessionId = current.conversation.sessionId ?: return
        val revision = current.conversation.revision ?: return fail(ChatUiErrors.MUTATION, "branch")
        val result = command(ChatUiErrors.MUTATION, "branch") {
            ports.history.branch(ChatMessageTarget(sessionId, messageId, revision))
        } ?: return
        openSession(result.sessionId)
    }

    suspend fun retry(messageId: String, variantId: String?) {
        val current = state.value
        val sessionId = current.conversation.sessionId ?: return
        val revision = current.conversation.revision ?: return fail(ChatUiErrors.MUTATION, "retry")
        val target = current.composer.targets.firstOrNull() ?: return fail(ChatUiErrors.MUTATION, "retry")
        command(ChatUiErrors.MUTATION, "retry") {
            val model = ChatModelRoutes.generationModel(target, sessionId, variantId) ?: error("chat model is incomplete")
            val intent = if (variantId == null) {
                ChatGenerationIntent.RetryMessage(messageId)
            } else {
                ChatGenerationIntent.RetryVariants(messageId)
            }
            ports.generation.submit(ChatGenerationRequest(ids().take(64), sessionId, revision, intent, listOf(model)))
        }
        reload(sessionId)
    }

    suspend fun edit(messageId: String, content: String) {
        val current = state.value
        val sessionId = current.conversation.sessionId ?: return
        val revision = current.conversation.revision ?: return fail(ChatUiErrors.MUTATION, "edit")
        val models = current.composer.targets.mapNotNull { ChatModelRoutes.generationModel(it, sessionId) }
        if (models.isEmpty() || content.isBlank()) return fail(ChatUiErrors.MUTATION, "edit")
        command(ChatUiErrors.MUTATION, "edit") {
            ports.generation.submit(
                ChatGenerationRequest(ids().take(64), sessionId, revision, ChatGenerationIntent.Edit(messageId, content), models),
            )
        }
    }

    suspend fun invokeContribution(id: String) {
        val code = contributions.invoke(id)
        update {
            it.copy(
                contributions = it.contributions.copy(
                    commands = contributions.commands(),
                    actions = contributions.actions(),
                    errorCode = code,
                ),
            )
        }
    }

    fun refreshContributions() = update {
        it.copy(contributions = it.contributions.copy(commands = contributions.commands(), actions = contributions.actions()))
    }

    private suspend fun mutate(messageId: String, stage: String, write: suspend (ChatMessageTarget) -> Unit) {
        val current = state.value
        val sessionId = current.conversation.sessionId ?: return
        val revision = current.conversation.revision ?: return fail(ChatUiErrors.MUTATION, stage)
        command(ChatUiErrors.MUTATION, stage) { write(ChatMessageTarget(sessionId, messageId, revision)) }
        reload(sessionId)
    }

    private suspend fun reload(sessionId: String) {
        val view = runCatching { ports.history.snapshot(sessionId) }.getOrNull() ?: return
        conversation = view.conversation
        val readOnly = ChatConversationProjection.readOnly(view.conversation)
        update {
            it.copy(
                conversation = it.conversation.copy(
                    revision = view.revision,
                    readOnly = readOnly,
                    messages = ChatConversationProjection.project(view.conversation, readOnly),
                ),
            )
        }
    }

    private suspend fun apply(taskId: TaskId, snapshot: ChatGenerationSnapshot) {
        val readback = snapshot.response
        conversation = readback?.let { ChatConversationProjection.merge(conversation, it) } ?: conversation
        publish(taskId, snapshot, readback?.sessionId)
        if (snapshot.state.terminal && readback != null) reload(readback.sessionId)
    }

    private fun publish(taskId: TaskId, snapshot: ChatGenerationSnapshot, sessionId: String?) {
        val chat = conversation
        val readOnly = chat?.let(ChatConversationProjection::readOnly) ?: false
        val messages = chat?.let { ChatConversationProjection.project(it, readOnly) } ?: state.value.conversation.messages
        update {
            it.copy(
                conversation = it.conversation.copy(
                    sessionId = sessionId ?: it.conversation.sessionId,
                    taskId = taskId,
                    running = !snapshot.state.terminal,
                    terminal = if (snapshot.state.terminal) snapshot.state.name else null,
                    messages = messages,
                ),
            )
        }
    }

    private suspend fun <T> command(code: String, stage: String, run: suspend () -> T): T? = runChatCommand(
        code,
        stage,
        logger,
        state.value.conversation.taskId,
        { rejected -> update { it.copy(errorCode = rejected) } },
        run,
    )

    private fun fail(code: String, stage: String) {
        update { it.copy(errorCode = code) }
        chatUiTrace(logger, stage, "rejected", System.nanoTime(), state.value.conversation.taskId)
    }

    private fun update(transform: (ChatWorkspaceState) -> ChatWorkspaceState) {
        mutable.value = transform(mutable.value)
    }

    companion object {
        const val MAX_TARGETS = 10
    }
}
