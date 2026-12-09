package com.deepstudent.app.runtime.terminal

import com.deepstudent.app.terminal.MainAgentTerminalSessions
import com.deepstudent.features.environments.api.EnvironmentPackagePlans
import com.deepstudent.features.terminal.api.TerminalCell
import com.deepstudent.features.terminal.api.TerminalPhase
import com.deepstudent.features.terminal.api.TerminalScreen
import com.deepstudent.features.terminal.api.TerminalSessionId
import com.deepstudent.features.terminal.api.TerminalSessionSnapshot
import com.deepstudent.features.terminal.api.TerminalSessionSummary
import com.deepstudent.features.terminal.api.TerminalSessions
import com.deepstudent.features.terminal.api.TerminalSize
import com.deepstudent.features.terminal.api.TerminalStyle
import com.deepstudent.features.terminal.api.TerminalTextFlags
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

internal fun deviceChat(
    root: File,
    vararg replies: List<String>,
    terminal: MainAgentTerminalSessions = S326DeviceToolsPty().owner,
    packages: suspend () -> EnvironmentPackagePlans? = { null },
): S326ShellChatFixture {
    val ports = MainAgentDevicePorts(
        S326_OWNER_UID,
        MainAgentTerminalPort { terminal },
        packages,
    )
    return S326ShellChatFixture(root, emptyMap(), *replies, compose = ports::appendTo)
}

internal class S326DeviceToolsPty : TerminalSessions {
    val id = TerminalSessionId("pty-s326")
    val owner = MainAgentTerminalSessions(this)
    private val visible = MutableStateFlow(TerminalSessionSnapshot(TerminalPhase.EXITED, syntheticScreen(), exitCode = 37))
    override val sessions = MutableStateFlow<List<TerminalSessionSummary>>(emptyList())

    override suspend fun open(size: TerminalSize): TerminalSessionId {
        check(sessions.value.isEmpty())
        sessions.value = listOf(TerminalSessionSummary(id, 1))
        return id
    }

    override fun observe(id: TerminalSessionId) = visible.takeIf { sessions.value.any { summary -> summary.id == id } }

    override suspend fun close(id: TerminalSessionId) {
        check(id == this.id)
        sessions.value = emptyList()
    }

    override suspend fun write(id: TerminalSessionId, text: String): Unit = error("Agent may not write PTY input")
    override suspend fun interrupt(id: TerminalSessionId): Unit = error("Agent may not send interrupts")
    override suspend fun resize(id: TerminalSessionId, size: TerminalSize): Unit = error("Agent may not resize the PTY")
    override suspend fun terminate(id: TerminalSessionId): Unit = error("Agent may not terminate the PTY directly")

    private fun syntheticScreen(): TerminalScreen {
        val style = TerminalStyle(0, 0)
        val headline = "visible-terminal".map { TerminalCell(it.toString(), style) } + listOf(
            TerminalCell("concealed", style.copy(flags = TerminalTextFlags.HIDDEN)),
            TerminalCell("中", style),
            TerminalCell("", style, continuation = true),
        )
        val wide = List(100) { TerminalCell("x", style) } + TerminalCell("right-edge", style)
        val rows = listOf(listOf(TerminalCell("history-only", style)), headline, wide) +
            List(22) { emptyList() } + listOf(listOf(TerminalCell("bottom-edge", style)))
        return TerminalScreen(TerminalSize(120, 25), rows, 1, 0, 0, false)
    }
}
