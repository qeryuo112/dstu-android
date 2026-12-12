package com.deepstudent.features.chat.ui

import kotlinx.coroutines.CancellationException

/** Typed `chat.composer.commands` surface; a contribution never reaches the host graph. */
class ChatComposerCommand(val id: String, val label: String, val run: suspend () -> Unit) {
    init {
        require(id.isNotBlank() && label.isNotBlank()) { "invalid composer command" }
    }

    override fun toString(): String = "ChatComposerCommand(id=$id)"
}

/** Typed `chat.message.actions` surface; the host stays an explicit S6.34 concern. */
class ChatMessageAction(val id: String, val label: String, val run: suspend () -> Unit) {
    init {
        require(id.isNotBlank() && label.isNotBlank()) { "invalid message action" }
    }

    override fun toString(): String = "ChatMessageAction(id=$id)"
}

/**
 * Presents, invokes and removes typed contributions. A failing contribution reports one fixed
 * error code and leaves the built-in composer usable.
 */
class ChatContributionHost {
    private val commands = LinkedHashMap<String, ChatComposerCommand>()
    private val actions = LinkedHashMap<String, ChatMessageAction>()

    fun present(command: ChatComposerCommand) {
        commands[command.id] = command
    }

    fun present(action: ChatMessageAction) {
        actions[action.id] = action
    }

    fun remove(id: String): Boolean = commands.remove(id) != null || actions.remove(id) != null

    fun commands(): List<ChatComposerCommand> = commands.values.toList()

    fun actions(): List<ChatMessageAction> = actions.values.toList()

    suspend fun invoke(id: String): String? {
        val run = commands[id]?.run ?: actions[id]?.run ?: return CONTRIBUTION_MISSING
        return try {
            run()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CONTRIBUTION_FAILED
        }
    }

    companion object {
        const val CONTRIBUTION_FAILED = "CHAT_UI_CONTRIBUTION_FAILED"
        const val CONTRIBUTION_MISSING = "CHAT_UI_CONTRIBUTION_MISSING"
    }
}
