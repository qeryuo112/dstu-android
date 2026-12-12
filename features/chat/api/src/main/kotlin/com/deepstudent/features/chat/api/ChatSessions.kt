package com.deepstudent.features.chat.api

import java.util.Collections

/**
 * S3.27 narrow read-only session list port.
 *
 * The list is a bounded page over the existing `chat_v2_sessions` table; it never loads a whole
 * history. Ordering is `updated_at DESC, id DESC` so a page boundary is stable even when several
 * sessions share the same update time.
 */
data class ChatSessionSummary(val sessionId: String, val title: String, val createdAt: String, val updatedAt: String) {
    init {
        require(ChatSessionIds.isReadable(sessionId)) { "unreadable chat session id" }
    }

    override fun toString(): String = "ChatSessionSummary(sessionId=$sessionId,updatedAt=$updatedAt)"
}

class ChatSessionPage(sessions: List<ChatSessionSummary>, val nextCursor: String?) {
    val sessions: List<ChatSessionSummary> = Collections.unmodifiableList(ArrayList(sessions))

    override fun toString(): String = "ChatSessionPage(count=${sessions.size})"
}

interface ChatSessionListPort {
    /** Returns one bounded page; [cursor] is the previous page's [ChatSessionPage.nextCursor]. */
    suspend fun list(limit: Int = DEFAULT_LIMIT, cursor: String? = null): ChatSessionPage

    companion object {
        const val DEFAULT_LIMIT = 20
        const val MAX_LIMIT = 50
    }
}

/** Only session identities the frozen generation contract can address are listable. */
object ChatSessionIds {
    private val READABLE = Regex("(?:sess_|agent_|subagent_)[A-Za-z0-9_-]{1,120}")

    fun isReadable(value: String): Boolean = READABLE.matches(value)
}

/** Display title rules; the fallback never exposes more than a bounded single line. */
object ChatSessionTitles {
    const val UNTITLED = "新会话"
    const val MAX_CHARS = 80

    fun display(title: String?, firstMessage: String?): String {
        val stored = title?.trim().orEmpty()
        if (stored.isNotEmpty()) return stored.take(MAX_CHARS)
        val fallback = sanitize(firstMessage.orEmpty())
        return if (fallback.isEmpty()) UNTITLED else fallback
    }

    private fun sanitize(value: String): String = value
        .map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }
        .joinToString(separator = "")
        .split(' ')
        .filter(String::isNotEmpty)
        .joinToString(separator = " ")
        .take(MAX_CHARS)
}
