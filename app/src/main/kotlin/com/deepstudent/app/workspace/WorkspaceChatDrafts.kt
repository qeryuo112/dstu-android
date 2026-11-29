package com.deepstudent.app.workspace

import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonFields
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatAttachmentOptionsPayload
import com.deepstudent.features.chat.api.ChatDraft
import com.deepstudent.features.chat.api.ChatModelConfirmationPayload
import com.deepstudent.features.chat.api.ChatPanelDrafts
import com.deepstudent.features.chat.api.ChatStreamRequest
import com.deepstudent.features.chat.api.ChatStreams
import com.deepstudent.features.chat.backend.attachment.ImportChatAttachment
import com.deepstudent.features.workspace.api.PanelId
import com.deepstudent.features.workspace.api.Workspace
import com.deepstudent.services.resources.api.StreamAttachmentRequest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.InputStream

internal class WorkspaceChatDrafts(
    private val workspace: Workspace,
    private val panel: PanelId,
    private val streams: ChatStreams,
    private val importer: ImportChatAttachment?,
) : ChatPanelDrafts {
    private val lock = Mutex()

    override suspend fun load(): ChatDraft = lock.withLock { read() }

    override suspend fun save(draft: ChatDraft) = lock.withLock { write(draft) }

    suspend fun attach(request: StreamAttachmentRequest, input: InputStream): ChatDraft = lock.withLock {
        val draft = read()
        require(draft.attachments.size < ChatAttachmentOptions.MAX_COUNT) { "too many chat attachments" }
        val reference = checkNotNull(importer) { "chat attachment import unavailable" }.import(request, input)
        val next = draft.copy(attachments = draft.attachments + reference)
        write(next)
        next
    }

    override suspend fun submit(draft: ChatDraft): TaskId = lock.withLock {
        write(draft)
        val model = draft.model.trim().takeIf(String::isNotEmpty)
        val attachments = if (draft.attachments.isEmpty()) null else ChatAttachmentOptions(draft.attachments, draft.images, draft.audio)
        streams.start(
            ChatStreamRequest(draft.endpoint, draft.prompt, model, attachments = attachments, confirmation = draft.currentConfirmation()),
        )
    }

    private suspend fun read(): ChatDraft {
        val stored = workspace.loadDraft(panel) ?: return ChatDraft()
        val value = JsonValue.parseObject(stored.bytes.decodeToString(throwOnInvalidSequence = true))
        require(JsonFields.integer(value, "version") == 1L) { "unsupported chat draft" }
        val options = ChatAttachmentOptionsPayload.decode(JsonFields.objectValue(value, "attachments"))
        return ChatDraft(
            JsonFields.string(value, "endpoint"),
            JsonFields.string(value, "prompt"),
            JsonFields.string(value, "model"),
            options.references,
            options.images,
            options.audio,
            JsonFields.optionalObject(value, "modelConfirmation")?.let(ChatModelConfirmationPayload::decode),
        )
    }

    private suspend fun write(value: ChatDraft) {
        require(value.endpoint.length <= 2048 && value.prompt.length <= 32_768 && value.model.length <= 512) { "chat draft too large" }
        val options = ChatAttachmentOptions(value.attachments, value.images, value.audio)
        val builder = JsonValue.Object.Builder().put("version", 1).put("endpoint", value.endpoint).put("prompt", value.prompt)
            .put("model", value.model).put("attachments", ChatAttachmentOptionsPayload.encode(options))
        value.confirmation?.let { builder.put("modelConfirmation", ChatModelConfirmationPayload.encode(it)) }
        val bytes = builder.build().literal().encodeToByteArray()
        workspace.updateDraft(panel, bytes)
    }
}
