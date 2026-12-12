package com.deepstudent.features.chat.ui

import com.deepstudent.core.common.id.CorrelationId
import com.deepstudent.core.common.id.TaskId
import com.deepstudent.core.common.json.JsonValue
import com.deepstudent.core.common.logging.LogLevel
import com.deepstudent.core.common.logging.LogRecord
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.ClockChecks
import com.deepstudent.features.chat.api.ChatAttachmentOptions
import com.deepstudent.features.chat.api.ChatPanelDrafts
import kotlinx.coroutines.CancellationException
import java.util.UUID

/** Command boundary log: correlation id, stage, outcome and duration only, never a body. */
internal fun chatUiTrace(logger: Logger, stage: String, outcome: String, started: Long, taskId: TaskId?) {
    val fields = JsonValue.Object.Builder().put("owner", "chat/ui").put("stage", stage).put("outcome", outcome)
        .put("duration_ms", ClockChecks.monotonicElapsedMillis(started, System.nanoTime()) ?: 0L).build()
    runCatching {
        logger.log(
            LogRecord(
                LogLevel.INFO,
                "chat.ui.$stage",
                taskId = taskId,
                correlationId = CorrelationId.parse(UUID.randomUUID().toString()),
                fields = fields,
            ),
        )
    }
}

/** Runs one UI command; a failure reports its fixed code and never throws into the caller. */
internal suspend fun <T> runChatCommand(
    code: String,
    stage: String,
    logger: Logger,
    taskId: TaskId?,
    onRejected: (String) -> Unit,
    run: suspend () -> T,
): T? {
    val started = System.nanoTime()
    return try {
        val result = run()
        chatUiTrace(logger, stage, "completed", started, taskId)
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        onRejected(code)
        chatUiTrace(logger, stage, "rejected", started, taskId)
        null
    }
}

internal fun chatAttachments(composer: ChatComposerState): ChatAttachmentOptions? =
    if (composer.attachments.isEmpty()) null else ChatAttachmentOptions(composer.attachments, composer.images, composer.audio)

/** Clears the stored draft only when it still holds exactly the text that was just sent. */
internal suspend fun clearSubmittedDraft(drafts: ChatPanelDrafts?, sent: String) {
    val stored = runCatching { drafts?.load() }.getOrNull() ?: return
    if (stored.prompt == sent) runCatching { drafts?.save(stored.copy(prompt = "")) }
}
