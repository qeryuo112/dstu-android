package com.deepstudent.app.terminal

import com.deepstudent.features.terminal.api.TerminalCommandException
import com.deepstudent.features.terminal.api.TerminalFailure
import com.deepstudent.features.terminal.api.TerminalSessionId
import com.deepstudent.features.terminal.api.TerminalSessionSnapshot
import com.deepstudent.features.terminal.api.TerminalSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.logging.Logger

internal data class AgentTerminalSession(val id: TerminalSessionId, val name: String)

internal class MainAgentTerminalSessions(private val delegate: TerminalSessions) : TerminalSessions by delegate {
    private data class SessionName(val chatSession: String, val name: String)
    private class RetainedSession(val id: TerminalSessionId, var agentOwns: Boolean = true)

    private val operations = Mutex()
    private val retained = mutableMapOf<SessionName, RetainedSession>()
    private val mutableAgentOwned = MutableStateFlow<List<AgentTerminalSession>>(emptyList())
    val agentOwned: StateFlow<List<AgentTerminalSession>> = mutableAgentOwned.asStateFlow()

    suspend fun openForAgent(chatSession: String, name: String): TerminalSessionId {
        require(SESSION_NAME.matches(name)) { "Invalid agent terminal session name" }
        val key = SessionName(chatSession, name)
        return operations.withLock {
            currentCoroutineContext().ensureActive()
            reclaimMissing()
            val existing = retained[key]
            if (existing != null) {
                if (!existing.agentOwns) throw TerminalCommandException(TerminalFailure.SESSION_CLOSED)
                return@withLock existing.id
            }
            check(retained.size < MAX_RETAINED) { "Agent terminal session limit reached" }
            acquire(key)
        }
    }

    suspend fun screenForAgent(chatSession: String, id: TerminalSessionId): TerminalSessionSnapshot? = operations.withLock {
        if (!ownedByAgent(chatSession, id)) return@withLock null
        val snapshot = delegate.observe(id)?.value
        if (snapshot == null) forget(id)
        snapshot
    }

    suspend fun closeForAgent(chatSession: String, id: TerminalSessionId): Boolean = operations.withLock {
        if (!ownedByAgent(chatSession, id)) return@withLock false
        if (delegate.observe(id) == null) {
            forget(id)
            return@withLock false
        }
        closeAndForget(id)
        true
    }

    suspend fun takeOver(id: TerminalSessionId): Boolean = operations.withLock { claim(id) }

    override suspend fun write(id: TerminalSessionId, text: String) {
        // Once claimed, Agent access is fenced; don't hold the mutex while the PTY accepts input.
        takeOver(id)
        delegate.write(id, text)
    }

    override suspend fun interrupt(id: TerminalSessionId) {
        takeOver(id)
        delegate.interrupt(id)
    }

    override suspend fun terminate(id: TerminalSessionId) = operations.withLock {
        claim(id)
        delegate.terminate(id)
    }

    override suspend fun close(id: TerminalSessionId) = operations.withLock {
        claim(id)
        closeAndForget(id)
    }

    private suspend fun acquire(key: SessionName): TerminalSessionId {
        val caller = currentCoroutineContext()
        // The delegate can register a PTY before suspension delivers its ID back to the caller.
        return withContext(NonCancellable) {
            caller.ensureActive()
            val id = delegate.open()
            try {
                caller.ensureActive()
            } catch (cancelled: CancellationException) {
                try {
                    delegate.close(id)
                } catch (failure: Exception) {
                    cancelled.addSuppressed(failure)
                }
                throw cancelled
            }
            retained[key] = RetainedSession(id)
            publish()
            id
        }
    }

    private suspend fun closeAndForget(id: TerminalSessionId) {
        try {
            delegate.close(id)
        } finally {
            if (delegate.observe(id) == null) forget(id)
        }
    }

    private fun claim(id: TerminalSessionId): Boolean {
        val session = retained.values.firstOrNull { it.id == id && it.agentOwns } ?: return false
        if (delegate.observe(id) == null) {
            forget(id)
            return false
        }
        session.agentOwns = false
        publish()
        terminalLog.info("event=session-handed-off session=${id.value}")
        return true
    }

    private fun ownedByAgent(chatSession: String, id: TerminalSessionId): Boolean =
        retained.any { (name, session) -> name.chatSession == chatSession && session.id == id && session.agentOwns }

    private fun forget(id: TerminalSessionId) {
        if (retained.values.removeAll { it.id == id }) publish()
    }

    private fun reclaimMissing() {
        if (retained.values.removeAll { delegate.observe(it.id) == null }) publish()
    }

    private fun publish() {
        mutableAgentOwned.value = retained.mapNotNull { (name, session) ->
            if (session.agentOwns) AgentTerminalSession(session.id, name.name) else null
        }
    }

    private companion object {
        const val MAX_RETAINED = 8
        val SESSION_NAME = Regex("[A-Za-z0-9._-]{1,40}")
        val terminalLog: Logger = Logger.getLogger("DstuTerminal")
    }
}
