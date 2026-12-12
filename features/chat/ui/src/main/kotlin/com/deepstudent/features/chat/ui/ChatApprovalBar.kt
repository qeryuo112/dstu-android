package com.deepstudent.features.chat.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.deepstudent.services.runtime.api.CapabilityAddress
import com.deepstudent.services.runtime.api.CapabilityTicket
import kotlinx.coroutines.launch

/** Only tickets of the current task and their exact address are decidable here. */
@Suppress("ktlint:standard:function-naming") // Compose entry points use PascalCase.
@Composable
internal fun ChatApprovalBar(
    controller: ChatWorkspaceController,
    state: ChatWorkspaceState,
    compact: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val approvals = state.approvals
    if (approvals.tickets.isEmpty()) {
        approvals.feedbackCode?.let { Text(it, Modifier.testTag("chat-approval-feedback")) }
        return
    }
    Column(modifier.fillMaxWidth().padding(if (compact) 0.dp else 8.dp)) {
        approvals.tickets.forEach { ticket ->
            ChatTicketCard(
                ticket,
                if (compact) 8.dp else 180.dp,
                if (compact) 0.dp else 8.dp,
                compact,
            ) { address, allow -> scope.launch { controller.decide(address, allow) } }
        }
        approvals.feedbackCode?.let { Text(it, Modifier.testTag("chat-approval-feedback")) }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun ChatTicketCard(
    ticket: CapabilityTicket,
    detailMaxHeight: Dp,
    cardPadding: Dp,
    compact: Boolean,
    onDecide: (CapabilityAddress, Boolean) -> Unit,
) {
    Card(Modifier.fillMaxWidth().testTag("chat-ticket")) {
        Column(Modifier.padding(cardPadding)) {
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(max = detailMaxHeight)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(ticket.operation.value)
                Text("调用方：${ticket.binding.caller.value} · ${ticket.binding.target.value}")
                Text("资源：${ticket.binding.resource.value}")
                ticket.reviewText?.let { Text(it) }
            }
            Row(Modifier.fillMaxWidth().then(if (compact) Modifier.height(48.dp) else Modifier)) {
                TextButton({ onDecide(ticket.address, false) }, Modifier.testTag("chat-approval-deny")) { Text("拒绝") }
                TextButton({ onDecide(ticket.address, true) }, Modifier.testTag("chat-approval-allow")) { Text("仅允许一次") }
            }
        }
    }
}
