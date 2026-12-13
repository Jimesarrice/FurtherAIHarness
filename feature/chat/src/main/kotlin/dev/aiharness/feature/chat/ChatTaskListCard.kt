package dev.aiharness.feature.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.aiharness.core.session.TaskItemStatus
import dev.aiharness.core.session.TaskListDisplay
import dev.aiharness.core.ui.components.AppCard
import dev.aiharness.core.ui.theme.Tokens

@Composable
internal fun ChatTaskListCard(display: TaskListDisplay, active: Boolean) {
    val items = display.snapshot.items
    val completed = items.count { it.status == TaskItemStatus.COMPLETED }
    val current = items.firstOrNull { it.status == TaskItemStatus.IN_PROGRESS }
    val phase = stringResource(when {
        completed == items.size -> R.string.chat_task_list_completed
        active -> R.string.chat_task_list_in_progress
        display.interrupted -> R.string.chat_task_list_interrupted
        else -> R.string.chat_task_list_unfinished
    })
    var expanded by rememberSaveable(display.snapshot.turnId) { mutableStateOf(false) }
    AppCard(modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs)) {
        Column(Modifier.padding(horizontal = Tokens.spaceMd)) {
            Row(Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f).padding(vertical = Tokens.spaceXs)) {
                    Text(stringResource(R.string.chat_task_list_title), style = MaterialTheme.typography.labelLarge)
                    Text(stringResource(R.string.chat_task_list_summary, completed, items.size, phase),
                        style = MaterialTheme.typography.bodySmall)
                    current?.let {
                        Text(stringResource(if (active) R.string.chat_task_list_current else R.string.chat_task_list_last_active, it.text),
                            style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                val label = stringResource(if (expanded) R.string.chat_task_list_collapse else R.string.chat_task_list_expand)
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.semantics { stateDescription = label }) { Text(label) }
            }
            if (expanded) Column(
                Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()).padding(bottom = Tokens.spaceSm),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
            ) {
                items.forEach { item ->
                    val status = stringResource(when (item.status) {
                        TaskItemStatus.PENDING -> R.string.chat_task_list_pending
                        TaskItemStatus.IN_PROGRESS -> R.string.chat_task_list_in_progress
                        TaskItemStatus.COMPLETED -> R.string.chat_task_list_completed
                        TaskItemStatus.BLOCKED -> R.string.chat_task_list_blocked
                    })
                    Text(stringResource(R.string.chat_task_list_item, status, item.text), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
