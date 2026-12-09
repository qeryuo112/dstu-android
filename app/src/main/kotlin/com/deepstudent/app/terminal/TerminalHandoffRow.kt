package com.deepstudent.app.terminal

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.launch

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun TerminalHandoffRow(sessions: MainAgentTerminalSessions) {
    val owned by sessions.agentOwned.collectAsState()
    if (owned.isEmpty()) return
    val scope = rememberCoroutineScope()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        owned.forEach { session ->
            key(session.id) {
                TextButton(
                    onClick = { scope.launch { sessions.takeOver(session.id) } },
                    modifier = Modifier.testTag("terminal-take-over-${session.id.value}"),
                ) { Text("接管终端 ${session.name}") }
            }
        }
    }
}
