package dev.aiharness.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.device.UnifiedTrash
import dev.aiharness.device.UnifiedTrash.Section
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal const val UNIFIED_TRASH_ROUTE = "settings/trash"

@HiltViewModel
internal class UnifiedTrashViewModel @Inject constructor(val trash: UnifiedTrash) : ViewModel()

internal sealed interface TrashRows {
    data object Loading : TrashRows
    data class Loaded(val entries: List<UnifiedTrash.Entry>) : TrashRows
    data class Failed(val detail: String) : TrashRows
}

internal enum class TrashConfirmation {
    REVIEW, FINAL;

    fun proceed(execute: () -> Unit): TrashConfirmation? = when (this) {
        REVIEW -> FINAL
        FINAL -> { execute(); null }
    }
}

@Composable
internal fun UnifiedTrashScreen(viewModel: UnifiedTrashViewModel = hiltViewModel()) {
    val trash = viewModel.trash
    val scope = rememberCoroutineScope()
    val rows = remember { mutableStateMapOf<Section, TrashRows>() }
    var query by rememberSaveable { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<UnifiedTrash.Preview?>(null) }
    var outcome by remember { mutableStateOf<UnifiedTrash.Outcome?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }

    for (section in Section.entries) {
        LaunchedEffect(trash, section, revision) {
            rows[section] = TrashRows.Loading
            try {
                if (section == Section.TODOS) trash.todoEntries.collect { rows[section] = TrashRows.Loaded(it) }
                else rows[section] = TrashRows.Loaded(trash.entries(section))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rows[section] = TrashRows.Failed(e.message.orEmpty())
            }
        }
    }

    fun perform(refresh: Boolean = true, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        failure = null
        outcome = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = e.message.orEmpty() }
            finally {
                if (refresh || failure != null) revision++
                busy = false
            }
        }
    }
    fun startPreview(section: Section, entry: UnifiedTrash.Entry?) = perform(refresh = false) {
        preview = trash.preview(section, entry)
    }

    UnifiedTrashContent(rows, query, { query = it }, busy, { revision++ },
        failure, outcome, ::startPreview, { entry -> perform { outcome = trash.restore(entry) } })

    preview?.let { snapshot ->
        TrashConfirmationDialog(snapshot, onDismiss = { preview = null }, onExecute = {
            perform { outcome = trash.purge(snapshot) }
        })
    }
}

@Composable
internal fun UnifiedTrashContent(
    rows: Map<Section, TrashRows>,
    query: String,
    onQueryChange: (String) -> Unit,
    busy: Boolean,
    refresh: () -> Unit,
    failure: String?,
    outcome: UnifiedTrash.Outcome?,
    startPreview: (Section, UnifiedTrash.Entry?) -> Unit,
    restore: (UnifiedTrash.Entry) -> Unit,
) {
    GroupedList {
        item("filter") {
            Column {
                Text(stringResource(R.string.s7_trash_description))
                OutlinedTextField(value = query, onValueChange = onQueryChange, singleLine = true,
                    label = { Text(stringResource(R.string.s7_trash_search)) }, modifier = Modifier.fillMaxWidth().testTag("trash-search"))
                TextButton(onClick = refresh, enabled = !busy) { Text(stringResource(R.string.s7_trash_refresh)) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        item("result") {
            failure?.let { Text(trashError(R.string.s7_trash_action_failed, it), Modifier.testTag("trash-error")) }
            outcome?.let { Text(trashOutcome(it), Modifier.testTag("trash-result")) }
        }
        for (section in Section.entries) {
            val state = rows[section] ?: TrashRows.Loading
            val all = (state as? TrashRows.Loaded)?.entries.orEmpty()
            val purgeableCount = all.count { it.canPurge }
            val visible = all.filter { it.title.contains(query.trim(), ignoreCase = true) }
            item("section-${section.name}") {
                val title = stringResource(section.titleRes)
                GroupedSection(header = title) {
                    when (state) {
                        TrashRows.Loading -> row { InfoRow(title, stringResource(R.string.s7_trash_loading)) }
                        is TrashRows.Failed -> row { InfoRow(title, trashError(R.string.s7_trash_read_failed, state.detail)) }
                        is TrashRows.Loaded -> {
                            if (visible.isEmpty()) row { InfoRow(title, stringResource(
                                if (all.isEmpty()) R.string.s7_trash_empty else R.string.s7_trash_no_matches)) }
                            if (purgeableCount > 0 && section != Section.TODOS) row {
                                TextButton(enabled = !busy, onClick = { startPreview(section, null) },
                                    modifier = Modifier.testTag("trash-clear-${section.name}")) {
                                    Text(stringResource(R.string.s7_trash_clear_count, purgeableCount))
                                }
                            }
                        }
                    }
                }
            }
            items(visible, key = { "${section.name}:${it.token}" }) { entry ->
                val date = remember(entry.deletedAt) { DateFormat.getDateTimeInstance().format(Date(entry.deletedAt)) }
                val detail = if (entry is UnifiedTrash.Entry.Backup) "${entry.source.target}\n$date" else date
                GroupedSection {
                    row { InfoRow(entry.title, detail) }
                    row {
                        Row {
                            if (entry.canRestore) TextButton(enabled = !busy, onClick = { restore(entry) },
                                modifier = Modifier.testTag("trash-restore-${entry.token}")) {
                                Text(stringResource(R.string.s7_trash_restore))
                            }
                            if (section != Section.TODOS && entry.canPurge) TextButton(enabled = !busy, onClick = { startPreview(section, entry) },
                                modifier = Modifier.testTag("trash-purge-${entry.token}")) {
                                Text(stringResource(R.string.s7_trash_delete))
                            }
                        }
                    }
                }
            }
        }
    }

}

@Composable
internal fun TrashConfirmationDialog(snapshot: UnifiedTrash.Preview, onDismiss: () -> Unit, onExecute: () -> Unit) {
    var round by remember(snapshot) { mutableStateOf(TrashConfirmation.REVIEW) }
    val onConfirm = {
        val next = round.proceed(onExecute)
        if (next == null) onDismiss() else round = next
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.s7_trash_confirm, round.ordinal + 1)) },
        text = {
            Column {
                Text(stringResource(R.string.s7_trash_warning, stringResource(snapshot.section.titleRes), snapshot.entries.size))
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(snapshot.entries, key = { it.token }) { entry ->
                        Text(if (entry is UnifiedTrash.Entry.Backup) entry.source.target else entry.title)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("trash-confirm-${round.ordinal + 1}")) {
                Text(stringResource(if (round == TrashConfirmation.REVIEW) R.string.s7_trash_continue
                    else if (snapshot.isPartition) R.string.s7_trash_clear_final else R.string.s7_trash_delete))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("trash-cancel")) { Text(stringResource(R.string.s7_trash_cancel)) } },
    )
}

private val Section.titleRes: Int get() = when (this) {
    Section.FILES -> R.string.s7_trash_files
    Section.PROJECTS -> R.string.s7_trash_projects
    Section.VIDEOS -> R.string.s7_trash_videos
    Section.TODOS -> R.string.s7_trash_todos
}

@Composable
private fun trashError(labelRes: Int, detail: String): String {
    val label = stringResource(labelRes)
    return when {
        detail.contains("TRASH_SNAPSHOT_CHANGED") || detail.contains("在确认期间发生变化") -> stringResource(R.string.s7_trash_changed)
        detail.isBlank() -> label
        else -> "$label\n$detail"
    }
}

@Composable
private fun trashOutcome(outcome: UnifiedTrash.Outcome): String = when (outcome) {
    UnifiedTrash.Outcome.Restored -> stringResource(R.string.s7_trash_restored)
    is UnifiedTrash.Outcome.TodoRejected -> stringResource(R.string.s7_trash_todo_stale)
    is UnifiedTrash.Outcome.FileResult -> if (outcome.result.isError) trashError(R.string.s7_trash_action_failed, outcome.result.content) else outcome.result.content
    is UnifiedTrash.Outcome.Purged -> with(outcome.result) {
        if (failures.isEmpty()) stringResource(R.string.s7_trash_deleted, deleted)
        else stringResource(R.string.s7_trash_purge_failures, deleted, failures.size) + "\n" + failures.joinToString("\n") { it.title }
    }
}
