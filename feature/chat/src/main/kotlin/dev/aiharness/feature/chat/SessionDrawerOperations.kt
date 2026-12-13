package dev.aiharness.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.aiharness.core.data.archive.SessionWriteBarrier
import dev.aiharness.core.data.db.SessionArchiveEntity
import dev.aiharness.core.data.db.SessionEntity
import dev.aiharness.core.data.repo.SessionDeletionPreview
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Restore committed; any notices are follow-up work, not transaction failures. */
data class SessionRestoreNotice(val cleanupPending: Boolean = false, val draftRefreshPending: Boolean = false)

internal enum class DrawerMutation { DELETE, ARCHIVE }
internal data class DrawerOperation(val mutation: DrawerMutation, val sessions: List<SessionEntity>)

private enum class ItemOutcome(val label: Int) {
    DONE(R.string.drawer_operation_done), BUSY(R.string.drawer_operation_busy), FAILED(R.string.drawer_operation_failed),
}

private data class ItemResult<T>(val outcome: ItemOutcome, val value: T? = null)

private suspend fun <T> runItem(work: suspend () -> T): ItemResult<T> = try {
    ItemResult(ItemOutcome.DONE, work())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: SessionWriteBarrier.Busy) {
    ItemResult(ItemOutcome.BUSY)
} catch (_: Exception) {
    ItemResult(ItemOutcome.FAILED)
}

@Composable
internal fun DrawerOperationDialog(
    request: DrawerOperation,
    previewDeletion: suspend (String) -> SessionDeletionPreview,
    onDelete: suspend (String, String) -> Unit,
    onArchive: suspend (String) -> Unit,
    onRemoved: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val deleting = request.mutation == DrawerMutation.DELETE
    var previews by remember(request) { mutableStateOf<Map<String, ItemResult<SessionDeletionPreview>>>(emptyMap()) }
    var results by remember(request) { mutableStateOf<Map<String, ItemResult<Unit>>>(emptyMap()) }
    var previewVersion by remember(request) { mutableStateOf(0) }
    var running by remember(request) { mutableStateOf(false) }
    var finished by remember(request) { mutableStateOf(false) }
    val preparing = deleting && previews.size < request.sessions.size
    LaunchedEffect(request, previewVersion) {
        if (deleting) {
            for (session in request.sessions) {
                if (results[session.id]?.outcome == ItemOutcome.DONE) continue
                previews = previews + (session.id to runItem { previewDeletion(session.id) })
            }
        }
    }
    val checked = request.sessions.filter { !deleting || previews[it.id]?.value != null }
    val confirmLabel = when {
        !deleting -> R.string.drawer_archive
        previews.values.any { it.value?.let { preview -> preview.meeting || preview.originals > 0 } == true } -> CoreR.string.session_trash_confirm
        else -> R.string.sessions_delete
    }
    val canRecheck = deleting && !running && !preparing && request.sessions.any {
        val outcome = (results[it.id] ?: previews[it.id])?.outcome
        outcome == ItemOutcome.FAILED || outcome == ItemOutcome.BUSY
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text(stringResource(if (deleting) R.string.sessions_delete_title else R.string.drawer_archive_title)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                if (deleting && request.sessions.size == 1) item {
                    Text(stringResource(R.string.sessions_delete_message, drawerSessionTitle(request.sessions.single().title)))
                } else item {
                    Text(stringResource(if (deleting) R.string.drawer_delete_selected_message else R.string.drawer_archive_message))
                }
                items(request.sessions, key = { it.id }) { session ->
                    val preview = previews[session.id]?.value
                    val result = results[session.id]?.outcome
                    Column(Modifier.testTag("drawer-result-${session.id}")) {
                        if (!deleting || request.sessions.size > 1) Text(drawerSessionTitle(session.title), style = MaterialTheme.typography.titleSmall)
                        when {
                            result != null -> DrawerOutcomeText(result)
                            running && session in checked -> Text(stringResource(if (deleting) CoreR.string.session_trash_moving else R.string.drawer_operation_running))
                            deleting && preview == null -> {
                                val failure = previews[session.id]?.outcome
                                if (failure == null) Text(stringResource(CoreR.string.session_trash_checking))
                                else DrawerOutcomeText(failure)
                            }
                            preview != null -> {
                                if (preview.meeting) Text(stringResource(CoreR.string.session_trash_meeting))
                                if (preview.originals > 0) Text(stringResource(CoreR.string.session_trash_originals, preview.originals))
                                if (preview.shared > 0) Text(stringResource(CoreR.string.session_trash_shared, preview.shared))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!finished && (checked.isNotEmpty() || !canRecheck)) {
                TextButton(enabled = !preparing && !running && checked.isNotEmpty(), onClick = {
                    if (running) return@TextButton
                    // Freeze the fingerprints the user just approved. Never refresh them during deletion.
                    val confirmed = checked.map { it.id to previews[it.id]?.value?.fingerprint }
                    running = true
                    scope.launch {
                        try {
                            for ((id, fingerprint) in confirmed) {
                                val result = runItem { if (deleting) onDelete(id, checkNotNull(fingerprint)) else onArchive(id) }
                                results = results + (id to result)
                                if (result.outcome == ItemOutcome.DONE) onRemoved(setOf(id))
                            }
                            finished = true
                        } finally { running = false }
                    }
                }) { Text(stringResource(confirmLabel)) }
            } else if (canRecheck) {
                TextButton(onClick = {
                    // Completed items remain completed; all other rows need a fresh preview and confirmation.
                    results = results.filterValues { it.outcome == ItemOutcome.DONE }
                    previews = results.mapValues { ItemResult(ItemOutcome.DONE) }
                    finished = false
                    previewVersion++
                }) { Text(stringResource(CoreR.string.session_trash_rechecking)) }
            }
        },
        dismissButton = {
            TextButton(enabled = !running, onClick = onDismiss) {
                Text(stringResource(if (finished) CoreR.string.common_close else CoreR.string.common_cancel))
            }
        },
    )
}

@Composable
internal fun DrawerArchiveDialog(
    archives: List<SessionArchiveEntity>,
    onRestore: suspend (String) -> SessionRestoreNotice,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var restoring by remember { mutableStateOf<String?>(null) }
    var completed by remember { mutableStateOf<Map<String, Pair<String, ItemResult<SessionRestoreNotice>>>>(emptyMap()) }
    val rows = (archives.map { it.sessionId to it.title } + completed.map { (id, result) -> id to result.first }).distinctBy { it.first }
    AlertDialog(
        onDismissRequest = { if (restoring == null) onDismiss() },
        title = { Text(stringResource(R.string.drawer_archives)) },
        text = {
            if (rows.isEmpty()) Text(stringResource(R.string.drawer_archives_empty))
            else LazyColumn(Modifier.heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                items(rows, key = { it.first }) { (id, title) ->
                    val result = completed[id]?.second
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).testTag("drawer-restore-result-$id")) {
                            Text(drawerSessionTitle(title))
                            if (restoring == id) Text(stringResource(R.string.drawer_operation_running))
                            else if (result != null) DrawerOutcomeText(result.outcome)
                            if (result?.value?.cleanupPending == true) Text(stringResource(R.string.drawer_restore_cleanup_pending))
                            if (result?.value?.draftRefreshPending == true) Text(stringResource(R.string.drawer_restore_draft_pending))
                        }
                        if (archives.any { it.sessionId == id } && result?.outcome != ItemOutcome.DONE) {
                            TextButton(enabled = restoring == null, modifier = Modifier.testTag("drawer-restore-$id"), onClick = {
                                if (restoring != null) return@TextButton
                                restoring = id
                                scope.launch {
                                    try { completed = completed + (id to (title to runItem { onRestore(id) })) }
                                    finally { restoring = null }
                                }
                            }) { Text(stringResource(R.string.drawer_restore)) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = restoring == null, onClick = onDismiss) { Text(stringResource(CoreR.string.common_close)) }
        },
    )
}

@Composable
private fun DrawerOutcomeText(outcome: ItemOutcome) {
    Text(stringResource(outcome.label), color = if (outcome == ItemOutcome.FAILED) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant)
}
