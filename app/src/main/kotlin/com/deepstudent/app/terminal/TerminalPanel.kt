package com.deepstudent.app.terminal

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.deepstudent.features.terminal.api.TerminalSessions
import com.deepstudent.features.terminal.ui.TerminalRoute

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun TerminalPanel(
    sessions: TerminalSessions,
    onClosePanel: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        if (sessions is MainAgentTerminalSessions) TerminalHandoffRow(sessions)
        TerminalRoute(
            query = sessions,
            commands = sessions,
            onClosePage = onClosePanel,
            modifier = Modifier.weight(1f),
        )
    }
}
