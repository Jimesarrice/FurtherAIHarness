package dev.aiharness.ui.settings

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.engine.ReadAloudCache
import dev.aiharness.agent.FileOperations
import dev.aiharness.agent.StorageFiles.Size
import dev.aiharness.agent.StorageInventory
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.components.ValueRow
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.StorageManagement
import dev.aiharness.navigation.Destination
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val STORAGE_SPACE_ROUTE = "settings/storage-space"

@HiltViewModel
internal class StorageManagementViewModel @Inject constructor(val storage: StorageManagement) : ViewModel()

@Composable
internal fun StorageManagementScreen(
    onNavigate: (String) -> Unit,
    viewModel: StorageManagementViewModel = hiltViewModel(),
) {
    val storage = viewModel.storage
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var usage by remember { mutableStateOf<Result<Map<String, StorageInventory.Category>>?>(null) }
    var projects by remember { mutableStateOf<Result<Size?>?>(null) }
    var cache by remember { mutableStateOf<Result<ReadAloudCache.Preview>?>(null) }
    var pending by remember { mutableStateOf<ReadAloudCache.Preview?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var receipt by remember { mutableStateOf<Result<ReadAloudCache.Result>?>(null) }
    var exports by remember(revision) { mutableStateOf<List<FileOperations.WorkspaceDeleteItem>>(emptyList()) }
    var pendingExports by remember(revision) { mutableStateOf<List<FileOperations.WorkspacePendingExport>>(emptyList()) }
    var discardExport by remember { mutableStateOf<FileOperations.WorkspacePendingExport?>(null) }
    var exportCursor by remember(revision) { mutableStateOf<String?>(null) }
    var scanning by remember(revision) { mutableStateOf(true) }
    var scanFailed by remember(revision) { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<FileOperations.WorkspaceDeleteItem?>(null) }
    var exportBusy by remember { mutableStateOf(false) }
    var exportReceipt by remember { mutableStateOf<ExportReceipt?>(null) }
    val busy = clearing || exportBusy

    LaunchedEffect(storage, revision, scanning) {
        if (scanning) {
            val page = storageCall { storage.workspaceExports(exportCursor) }.getOrNull()
            scanFailed = page == null
            if (page != null) {
                exports = (exports + page.items).distinctBy { it.path }
                pendingExports = (pendingExports + page.pendingExports).distinctBy { it.path }
                exportCursor = page.nextCursor
            }
            scanning = false
        }
    }
    LaunchedEffect(storage, revision) { usage = null; usage = storageCall { storage.usage() } }
    LaunchedEffect(storage, revision) { projects = null; projects = storageCall { storage.sharedProjects() } }
    LaunchedEffect(storage, revision) { cache = null; cache = storageCall { storage.cachePreview() } }

    val cachePlan = cache?.getOrNull()
    GroupedList {
        item("usage") {
            GroupedSection(header = stringResource(R.string.s7_storage_space_title),
                footer = stringResource(R.string.s7_storage_scope)) {
                val sizes = usage?.getOrNull()
                if (sizes == null) row { Text(storageReadStatus(usage), Modifier.padding(Tokens.spaceLg)) }
                else {
                    row { ValueRow(stringResource(R.string.s7_storage_total),
                        usageLabel(StorageInventory.aggregate(usageRows.flatMap { it.first }.map(sizes::get)))) }
                    for ((ids, label) in usageRows) {
                        val measured = StorageInventory.aggregate(ids.map(sizes::get))
                        row { ValueRow(stringResource(label), usageLabel(measured)) }
                    }
                }
                row {
                    val status = projects
                    val size = status?.getOrNull()
                    val label = when {
                        size != null -> sizeLabel(size)
                        status?.isSuccess == true -> stringResource(R.string.s7_storage_project_permission)
                        else -> storageReadStatus(status)
                    }
                    ValueRow(stringResource(R.string.s7_storage_projects), label)
                }
                row { TextButton(onClick = { revision++ }, enabled = !busy) { Text(stringResource(R.string.s7_storage_refresh)) } }
            }
        }
        item("manage") {
            GroupedSection(header = stringResource(R.string.s7_storage_manage)) {
                row { NavRow(stringResource(R.string.s7_model_downloads)) { onNavigate(MODEL_DOWNLOADS_ROUTE) } }
                row { NavRow(stringResource(R.string.s7_trash_title)) { onNavigate(UNIFIED_TRASH_ROUTE) } }
            }
        }
        item("workspace-files") { StorageWorkspaceNavigation(onNavigate) }
        item("managed-exports") {
            GroupedSection(header = stringResource(R.string.s7_storage_exports_title),
                footer = stringResource(R.string.s7_storage_exports_scope)) {
                if (scanning || scanFailed || exports.isEmpty() || exportCursor != null) row {
                    val status = when {
                        scanning -> R.string.s7_storage_exports_loading
                        scanFailed -> R.string.s7_storage_exports_scan_failed
                        exportCursor != null -> R.string.s7_storage_exports_more
                        else -> R.string.s7_storage_exports_empty
                    }
                    Text(stringResource(status), Modifier.padding(Tokens.spaceLg))
                }
            }
        }
        exportReceipt?.let { result ->
            item("managed-export-receipt") {
                GroupedSection {
                    row { Text(stringResource(result.message), Modifier.padding(Tokens.spaceLg).testTag("storage-export-result")) }
                    result.token?.let { token ->
                        row { Text(stringResource(R.string.s7_storage_export_token, token), Modifier.padding(Tokens.spaceLg)) }
                        row {
                            TextButton(enabled = !busy, modifier = Modifier.testTag("storage-export-undo"), onClick = {
                                if (!clearing && !exportBusy) {
                                    exportBusy = true
                                    scope.launch {
                                        try {
                                            val restored = storageCall { storage.restoreWorkspaceExport(token) }.getOrNull() == true
                                            exportReceipt = if (restored) ExportReceipt(R.string.s7_storage_export_restored)
                                                else ExportReceipt(R.string.s7_storage_export_restore_failed, token)
                                        } finally { revision++; exportBusy = false }
                                    }
                                }
                            }) { Text(stringResource(R.string.s7_storage_export_undo)) }
                        }
                    }
                }
            }
        }
        items(exports, key = { "managed-export:${it.path}" }) { entry ->
            GroupedSection {
                row { ValueRow(entry.path, byteLabel(entry.bytes)) }
                row {
                    TextButton(enabled = !busy, onClick = { pendingExport = entry },
                        modifier = Modifier.testTag("storage-export-move-${entry.path}")) {
                        Text(stringResource(R.string.s7_storage_export_move))
                    }
                }
            }
        }
        items(pendingExports, key = { "pending-export:${it.path}" }) { entry ->
            GroupedSection(header = stringResource(R.string.s7_storage_export_pending)) {
                row { ValueRow(entry.path, byteLabel(entry.bytes)) }
                row {
                    TextButton(enabled = !busy, onClick = { discardExport = entry },
                        modifier = Modifier.testTag("storage-export-discard-${entry.path}")) {
                        Text(stringResource(R.string.s7_storage_export_discard))
                    }
                }
            }
        }
        if (exportCursor != null || scanFailed) {
            item("managed-export-next") {
                TextButton(onClick = { scanning = true }, enabled = !busy && !scanning,
                    modifier = Modifier.testTag("storage-export-load-more")) {
                    Text(stringResource(if (scanFailed) R.string.s7_storage_exports_retry else R.string.s7_storage_exports_load_more))
                }
            }
        }
        item("cache") {
            GroupedSection(header = stringResource(R.string.s7_storage_cache_cleanup), footer = stringResource(R.string.s7_storage_cache_scope)) {
                row {
                    val value = when {
                        clearing -> stringResource(R.string.s7_storage_clearing)
                        cachePlan == null -> storageReadStatus(cache)
                        else -> byteLabel(cachePlan.bytes)
                    }
                    ValueRow(stringResource(R.string.s7_storage_reclaimable), value)
                }
                if (cachePlan != null && cachePlan.entries.isNotEmpty()) row {
                    TextButton(onClick = { pending = cachePlan }, enabled = !busy, modifier = Modifier.testTag("storage-clear-cache")) {
                        Text(stringResource(R.string.s7_storage_cache_cleanup))
                    }
                }
                receipt?.let { result -> row {
                    val clear = result.getOrNull()
                    val message = when {
                        result.exceptionOrNull()?.message == "CACHE_SNAPSHOT_CHANGED" -> stringResource(R.string.s7_storage_snapshot_changed)
                        clear == null -> stringResource(R.string.s7_storage_clear_failed)
                        else -> stringResource(R.string.s7_storage_clear_result, clear.deleted, byteLabel(clear.bytes), clear.failed)
                    }
                    Text(message, Modifier.padding(Tokens.spaceLg).testTag("storage-clear-result"), style = AppType.Body)
                } }
            }
        }
        if (cachePlan != null && cachePlan.entries.isNotEmpty()) {
            item("quick-delete") { Text(stringResource(R.string.s7_storage_quick_delete), style = AppType.Subhead) }
            items(cachePlan.entries, key = { it.name }) { entry ->
                GroupedSection {
                    row { ValueRow(entry.name, byteLabel(entry.bytes)) }
                    row {
                        TextButton(enabled = !busy, onClick = { pending = storage.select(cachePlan, entry) },
                            modifier = Modifier.testTag("storage-delete-${entry.name}")) {
                            Text(stringResource(R.string.s7_storage_delete))
                        }
                    }
                }
            }
        }
    }

    pendingExport?.let { entry ->
        WorkspaceExportConfirmation(entry, onDismiss = { pendingExport = null }, onConfirm = {
            if (pendingExport === entry && !clearing && !exportBusy) {
                pendingExport = null
                exportBusy = true
                exportReceipt = null
                scope.launch {
                    try {
                        val result = storageCall { storage.trashWorkspaceExport(entry) }.getOrNull()
                        exportReceipt = when {
                            result?.failed == false && result.undoToken != null -> ExportReceipt(R.string.s7_storage_export_moved, result.undoToken)
                            result?.undoToken != null -> ExportReceipt(R.string.s7_storage_export_recovery, result.undoToken)
                            else -> ExportReceipt(R.string.s7_storage_export_failed)
                        }
                    } finally { revision++; exportBusy = false }
                }
            }
        })
    }

    discardExport?.let { entry ->
        AlertDialog(
            onDismissRequest = { discardExport = null },
            title = { Text(stringResource(R.string.s7_storage_export_discard_confirm)) },
            text = { Column {
                Text(entry.path)
                Text(byteLabel(entry.bytes))
                Text(stringResource(R.string.s7_storage_export_discard_warning))
            } },
            dismissButton = { TextButton(onClick = { discardExport = null }) { Text(stringResource(R.string.s7_trash_cancel)) } },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                if (discardExport === entry && !clearing && !exportBusy) {
                    discardExport = null
                    exportBusy = true
                    exportReceipt = null
                    scope.launch {
                        try {
                            val result = storageCall { storage.discardPendingWorkspaceExport(entry) }
                            exportReceipt = ExportReceipt(if (result.isSuccess) R.string.s7_storage_export_discarded
                                else R.string.s7_storage_export_discard_failed)
                        } finally { revision++; exportBusy = false }
                    }
                }
            }) { Text(stringResource(R.string.s7_storage_export_discard), color = MaterialTheme.colorScheme.error) } },
        )
    }

    pending?.let { plan ->
        StorageDeleteDialog(plan, onDismiss = { pending = null }, onConfirm = {
            if (pending === plan && !clearing && !exportBusy) {
                pending = null
                clearing = true
                receipt = null
                scope.launch {
                    try { receipt = storageCall { storage.clear(plan) } }
                    finally { cache = null; revision++; clearing = false }
                }
            }
        })
    }
}

private data class ExportReceipt(val message: Int, val token: String? = null)

@Composable
internal fun WorkspaceExportConfirmation(
    entry: FileOperations.WorkspaceDeleteItem,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.s7_storage_export_confirm)) },
        text = { Column {
            Text(entry.path)
            Text(byteLabel(entry.bytes))
            Text(stringResource(R.string.s7_storage_export_warning))
        } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("storage-export-cancel")) {
            Text(stringResource(R.string.s7_trash_cancel))
        } },
        confirmButton = { TextButton(onClick = onConfirm, modifier = Modifier.testTag("storage-export-confirm")) {
            Text(stringResource(R.string.s7_storage_export_move))
        } },
    )
}

@Composable
internal fun StorageWorkspaceNavigation(onNavigate: (String) -> Unit) {
    GroupedSection(
        header = stringResource(R.string.s7_storage_workspace_manage),
        footer = stringResource(R.string.s7_storage_workspace_scope),
    ) {
        val destination = Destination.WORKSPACE_FILES
        row { NavRow(stringResource(destination.labelRes)) { onNavigate(destination.route) } }
    }
}

@Composable
internal fun StorageDeleteDialog(plan: ReadAloudCache.Preview, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val entry = plan.entries.singleOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.s7_storage_confirm)) },
        text = { Column {
            Text(stringResource(R.string.s7_storage_delete_warning, plan.entries.size, byteLabel(plan.bytes)))
            entry?.let {
                Text(it.name)
                Text(remember(it.modified) { DateFormat.getDateTimeInstance().format(Date(it.modified.toMillis())) })
            }
        } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("storage-cancel")) {
            Text(stringResource(R.string.s7_trash_cancel))
        } },
        confirmButton = { TextButton(onClick = onConfirm, modifier = Modifier.testTag("storage-confirm")) {
            Text(stringResource(R.string.s7_storage_delete), color = MaterialTheme.colorScheme.error)
        } },
    )
}

private suspend inline fun <T> storageCall(block: () -> T): Result<T> = try { Result.success(block()) }
catch (error: CancellationException) { throw error }
catch (error: Exception) { Result.failure(error) }

@Composable private fun storageReadStatus(result: Result<*>?): String = stringResource(
    if (result == null) R.string.s7_storage_loading else R.string.s7_storage_read_failed,
)

@Composable private fun byteLabel(bytes: Long) = Formatter.formatFileSize(LocalContext.current, bytes)

@Composable private fun usageLabel(usage: StorageInventory.Usage): String {
    if (!usage.available) return stringResource(R.string.s7_storage_category_unavailable)
    val bytes = byteLabel(usage.size.bytes)
    return if (usage.incomplete) stringResource(R.string.s7_storage_partial, bytes) else bytes
}

@Composable private fun sizeLabel(size: Size): String {
    val bytes = byteLabel(size.bytes)
    return if (size.errors > 0 || size.limited) stringResource(R.string.s7_storage_partial, bytes) else bytes
}

private val usageRows = listOf(
    listOf("models") to R.string.s7_storage_chat_models,
    listOf("speech_models") to R.string.s7_storage_speech_models,
    listOf("image_models") to R.string.s7_storage_image_models,
    listOf("workspace") to R.string.s7_storage_workspace,
    listOf("databases") to R.string.s7_storage_database,
    listOf("cache", "code_cache", "external_cache") to R.string.s7_storage_cache,
    listOf("preferences", "no_backup", "other_files", "other_private", "other_external") to R.string.s7_storage_other,
)
