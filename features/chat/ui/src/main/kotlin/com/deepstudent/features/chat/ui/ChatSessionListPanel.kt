package com.deepstudent.features.chat.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.deepstudent.features.chat.api.ChatSessionSummary
import kotlinx.coroutines.launch

@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun ChatSessionListPanel(controller: ChatWorkspaceController, state: ChatWorkspaceState, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val list = state.list
    Column(modifier.heightIn(max = 180.dp).fillMaxHeight().testTag("chat-session-list").padding(8.dp)) {
        if (list.sessions.isEmpty() && !list.loading) Text("暂无会话", Modifier.testTag("chat-session-empty"))
        LazyColumn(Modifier.fillMaxWidth()) {
            items(list.sessions, key = ChatSessionSummary::sessionId) { session ->
                ChatSessionRow(session, session.sessionId == state.conversation.sessionId) {
                    scope.launch { controller.openSession(it) }
                }
            }
        }
        if (list.nextCursor != null) {
            TextButton({ scope.launch { controller.refreshSessions(list.nextCursor) } }, Modifier.testTag("chat-sessions-more")) {
                Text("更多会话")
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatSessionRow(session: ChatSessionSummary, selected: Boolean, onSelect: (String) -> Unit) {
    TextButton(
        { onSelect(session.sessionId) },
        Modifier.fillMaxWidth().testTag("chat-session-${session.sessionId}"),
    ) {
        Text(
            if (selected) "● ${session.title}" else session.title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
