package dev.aiharness.feature.workspace

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppCard
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Browses [root] locally. The host's FileProvider must map this directory for open/share. */
@Composable
fun FilesTab(
    root: File,
    fileProviderAuthority: String,
    modifier: Modifier = Modifier,
    onScan: (() -> Unit)? = null,
    scanVersion: Int = 0,
) {
    val context = LocalContext.current
    val browser = remember(root) { FileBrowserModel(root) }
    val scope = rememberCoroutineScope()
    var relative by rememberSaveable(root.path) { mutableStateOf("") }
    var search by rememberSaveable(root.path, relative) { mutableStateOf("") }
    var refresh by remember(browser) { mutableIntStateOf(0) }
    var entries by remember(browser, relative) { mutableStateOf<List<BrowserEntry>?>(null) }
    var listFailed by remember(browser, relative) { mutableStateOf(false) }
    var busy by remember(browser) { mutableStateOf(false) }
    var error by remember(browser) { mutableStateOf<Int?>(null) }
    var dialog by remember(browser) { mutableStateOf<FilesDialog?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    LaunchedEffect(scanVersion) {
        if (scanVersion > 0) { relative = ""; search = ""; refresh++ }
    }
    val directory = relative
    LaunchedEffect(browser, directory, refresh) {
        try {
            entries = withContext(Dispatchers.IO) { browser.list(directory) }
            listFailed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            entries = null
            listFailed = true
        }
    }

    fun navigate(path: String) {
        relative = path
        error = null
    }

    fun closeDialog() {
        dialog = null
        error = null
    }

    fun <T> perform(
        @StringRes failure: Int,
        refreshAfter: Boolean = false,
        work: () -> T,
        completed: (T) -> Unit,
    ) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                completed(withContext(Dispatchers.IO) { work() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when (e) {
                    is ActivityNotFoundException -> R.string.files_error_no_app
                    is ProtectedFolderException -> R.string.files_error_protected_folder
                    is ManagedExportException -> R.string.files_error_managed_export
                    is TextFileChangedException -> R.string.files_error_changed
                    is TextFileTooLargeException -> R.string.files_error_size
                    else -> failure
                }
            } finally {
                if (refreshAfter) refresh++
                busy = false
            }
        }
    }

    fun external(entry: BrowserEntry, share: Boolean) {
        perform(R.string.files_error_external, work = {
            externalFileChooser(context, fileProviderAuthority, browser.regularFile(entry.relativePath), share)
        }) { context.startActivity(it) }
    }

    fun open(entry: BrowserEntry) {
        if (entry.isFolder) {
            navigate(entry.relativePath)
        } else {
            perform(R.string.files_error_open, work = {
                val file = browser.regularFile(entry.relativePath)
                val preview = when {
                    entry.kind == BrowserFileKind.IMAGE -> {
                        val bitmap = decodePreview(file) ?: throw IOException("Image preview unavailable")
                        FilesDialog.Preview(entry, bitmap)
                    }
                    entry.kind == BrowserFileKind.PDF -> FilesDialog.Pdf(entry, browser, file)
                    entry.kind == BrowserFileKind.OFFICE -> when (workspaceDocumentFormat(file)) {
                        WorkspaceDocumentFormat.DOCX, WorkspaceDocumentFormat.XLSX, WorkspaceDocumentFormat.PPTX ->
                            FilesDialog.Office(entry, browser, file, requireNotNull(workspaceDocumentFormat(file)))
                        else -> null
                    }
                    entry.kind == BrowserFileKind.TEXT || canSniffText(file) -> {
                        readEditableText(file)?.let { FilesDialog.Edit(entry, it) }
                    }
                    else -> null
                }
                if (preview != null) FileOpenResult.Display(preview)
                else FileOpenResult.Chooser(externalFileChooser(context, fileProviderAuthority, file, share = false))
            }) { result ->
                when (result) {
                    is FileOpenResult.Display -> dialog = result.content
                    is FileOpenResult.Chooser -> context.startActivity(result.intent)
                }
            }
        }
    }

    BackHandler(enabled = relative.isNotEmpty() || busy) {
        if (!busy) navigate(relative.substringBeforeLast('/', ""))
    }

    val visibleEntries = remember(entries, search) {
        entries.orEmpty().filter { it.name.contains(search.trim(), ignoreCase = true) }
    }
    Column(modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "/$relative",
                    modifier = Modifier.weight(1f),
                    style = AppType.Subhead,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                AppButton(
                    enabled = !busy && !listFailed && entries != null,
                    onClick = {
                        error = null
                        dialog = FilesDialog.Name(relative)
                    },
                ) { Text(stringResource(R.string.files_new_folder)) }
            }
            if (onScan != null) TextButton(onClick = onScan, enabled = !busy) {
                Icon(AppIcons.Scan, contentDescription = null)
                Text(stringResource(R.string.s7_workspace_scan), Modifier.padding(start = Tokens.spaceSm))
            }
            AppTextField(
                value = search,
                onValueChange = { search = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.files_search)) },
                leadingIcon = { Icon(AppIcons.Search, contentDescription = null) },
                singleLine = true,
            )
            if (dialog == null) FileError(error)
            if (busy || (entries == null && !listFailed)) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        key(relative) {
            WorkspaceList(modifier = Modifier.weight(1f)) {
                if (relative.isNotEmpty()) {
                    item {
                        AppCard(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                            navigate(relative.substringBeforeLast('/', ""))
                        }) {
                            Row(
                                Modifier.padding(Tokens.spaceMd),
                                horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(AppIcons.Back, contentDescription = null)
                                Text(stringResource(R.string.files_up), style = AppType.Subhead)
                            }
                        }
                    }
                }
                when {
                    listFailed -> item {
                        FileError(R.string.files_error_list)
                        TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.files_retry)) }
                    }
                    entries != null && visibleEntries.isEmpty() -> item {
                        Text(
                            text = stringResource(if (entries.isNullOrEmpty()) R.string.files_empty else R.string.files_no_matches),
                            style = AppType.Subhead,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(visibleEntries, key = { it.relativePath }) { entry ->
                    FileEntryCard(
                        entry = entry,
                        enabled = !busy,
                        onOpen = { open(entry) },
                        onExternal = { external(entry, share = false) },
                        onShare = { external(entry, share = true) },
                        onRename = {
                            if (browser.affectsManaged(entry.relativePath)) error = R.string.files_error_managed_export
                            else {
                                error = null
                                dialog = FilesDialog.Name(relative, entry)
                            }
                        },
                        onDelete = {
                            if (browser.affectsManaged(entry.relativePath)) error = R.string.files_error_managed_export
                            else {
                                error = null
                                dialog = FilesDialog.Delete(entry)
                            }
                        },
                    )
                }
            }
        }
    }

    when (val content = dialog) {
        is FilesDialog.Name -> FileNameDialog(content, busy, error, ::closeDialog) { name ->
            perform(R.string.files_error_change, refreshAfter = true, work = {
                if (content.entry == null) browser.createFolder(content.directory, name)
                else browser.rename(content.entry, name)
            }) { problem ->
                when (problem) {
                    FileNameProblem.INVALID -> error = R.string.files_error_name
                    FileNameProblem.EXISTS -> error = R.string.files_error_exists
                    null -> closeDialog()
                }
            }
        }
        is FilesDialog.Delete -> FileDeleteDialog(content.entry, busy, error, ::closeDialog) {
            perform(R.string.files_error_delete, refreshAfter = true, work = {
                browser.delete(content.entry)
            }) { closeDialog() }
        }
        is FilesDialog.Preview -> FullScreenFileDialog(content.entry.name, ::closeDialog, actions = {
            IconButton(onClick = ::closeDialog) {
                Icon(AppIcons.Close, contentDescription = stringResource(CoreR.string.common_close))
            }
        }) {
            Image(
                bitmap = content.bitmap,
                contentDescription = content.entry.name,
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentScale = ContentScale.Fit,
            )
        }
        is FilesDialog.Pdf -> PdfFileDialog(content, ::closeDialog) { external(content.entry, share = false) }
        is FilesDialog.Office -> OfficeFileDialog(content, ::closeDialog) { external(content.entry, share = false) }
        is FilesDialog.Edit -> FileEditorDialog(content, busy, error, ::closeDialog) { text ->
            perform(R.string.workspace_error_save, refreshAfter = true, work = {
                browser.saveText(content.entry.relativePath, content.original, text)
            }) { closeDialog() }
        }
        null -> Unit
    }
}

private sealed interface FileOpenResult {
    data class Display(val content: FilesDialog) : FileOpenResult
    data class Chooser(val intent: Intent) : FileOpenResult
}

private sealed interface FilesDialog {
    data class Name(val directory: String, val entry: BrowserEntry? = null) : FilesDialog
    data class Delete(val entry: BrowserEntry) : FilesDialog
    data class Preview(val entry: BrowserEntry, val bitmap: ImageBitmap) : FilesDialog
    data class Pdf(val entry: BrowserEntry, val browser: FileBrowserModel, val file: File) : FilesDialog
    data class Office(val entry: BrowserEntry, val browser: FileBrowserModel, val file: File, val format: WorkspaceDocumentFormat) : FilesDialog
    data class Edit(val entry: BrowserEntry, val original: String) : FilesDialog
}

@Composable
private fun FileEntryCard(
    entry: BrowserEntry,
    enabled: Boolean,
    onOpen: () -> Unit,
    onExternal: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val date = remember(entry.modifiedAt, androidx.compose.ui.platform.LocalConfiguration.current) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(entry.modifiedAt))
    }
    val metadata = if (entry.isFolder) date else stringResource(
        R.string.files_metadata, Formatter.formatShortFileSize(context, entry.size), date,
    )
    var expanded by remember { mutableStateOf(false) }
    AppCard(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onOpen)) {
        Row(
            Modifier.fillMaxWidth().padding(Tokens.spaceMd),
            horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = when (entry.kind) {
                    BrowserFileKind.FOLDER -> AppIcons.Folder
                    BrowserFileKind.IMAGE -> AppIcons.Device
                    BrowserFileKind.PDF -> AppIcons.Copy
                    BrowserFileKind.OFFICE -> AppIcons.Copy
                    BrowserFileKind.TEXT -> AppIcons.Chat
                    BrowserFileKind.OTHER -> AppIcons.Memory
                },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                Text(entry.name, style = AppType.Headline, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(metadata, style = AppType.Footnote, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box {
                IconButton(onClick = { expanded = true }, enabled = enabled) {
                    Icon(AppIcons.MoreVert, stringResource(R.string.files_item_actions, entry.name))
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    fun select(action: () -> Unit) {
                        expanded = false
                        action()
                    }
                    if (!entry.isFolder) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.files_open_with)) }, onClick = { select(onExternal) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.files_share)) }, onClick = { select(onShare) })
                    }
                    DropdownMenuItem(text = { Text(stringResource(R.string.files_rename)) }, onClick = { select(onRename) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.workspace_delete)) }, onClick = { select(onDelete) })
                }
            }
        }
    }
}

@Composable
private fun FileNameDialog(
    dialog: FilesDialog.Name,
    busy: Boolean,
    @StringRes error: Int?,
    onCancel: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember(dialog) { mutableStateOf(dialog.entry?.name.orEmpty()) }
    val creating = dialog.entry == null
    AlertDialog(
        containerColor = MaterialTheme.colorScheme.surface,
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text(stringResource(if (creating) R.string.files_new_folder else R.string.files_rename)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                AppTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    singleLine = true,
                    label = { Text(stringResource(R.string.files_name)) },
                )
                FileError(error)
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = !busy) {
                Text(stringResource(if (creating) R.string.workspace_create else CoreR.string.common_save))
            }
        },
        dismissButton = { FileCancelButton(busy, onCancel) },
    )
}

@Composable
private fun FileDeleteDialog(
    entry: BrowserEntry,
    busy: Boolean,
    @StringRes error: Int?,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        containerColor = MaterialTheme.colorScheme.surface,
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text(stringResource(R.string.workspace_delete)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                Text(stringResource(if (entry.isFolder) R.string.files_delete_folder else R.string.files_delete_file, entry.name))
                FileError(error)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !busy) { Text(stringResource(R.string.workspace_delete)) }
        },
        dismissButton = { FileCancelButton(busy, onCancel) },
    )
}

@Composable
private fun PdfFileDialog(dialog: FilesDialog.Pdf, onClose: () -> Unit, onExternal: () -> Unit) {
    val renderer = remember(dialog) {
        WorkspacePdfRenderer(
            WorkspacePreviewSource(
                { dialog.browser.regularFile(dialog.entry.relativePath) },
                checkpoint = { if (Thread.currentThread().isInterrupted) throw CancellationException() },
            ),
        )
    }
    var pageCount by remember(dialog) { mutableIntStateOf(0) }
    var page by remember(dialog) { mutableIntStateOf(0) }
    var result by remember(dialog) { mutableStateOf<WorkspacePreviewResult<PdfPage>>(WorkspacePreviewResult.Failed(PreviewFailure.UNAVAILABLE)) }
    DisposableEffect(renderer) { onDispose { renderer.close() } }
    LaunchedEffect(renderer) {
        result = withContext(Dispatchers.IO) {
            previewResult {
                renderer.open().also { pageCount = it.count }
                renderer.render(page)
            }
        }
    }
    LaunchedEffect(renderer, page, pageCount) {
        if (pageCount > 0) result = withContext(Dispatchers.IO) { previewResult { renderer.render(page) } }
    }
    FullScreenFileDialog(dialog.entry.name, onClose, actions = {
        IconButton(onClick = onClose) { Icon(AppIcons.Close, contentDescription = stringResource(CoreR.string.common_close)) }
    }) {
        when (val state = result) {
            is WorkspacePreviewResult.Ready -> {
                Image(
                    bitmap = state.value.bitmap,
                    contentDescription = dialog.entry.name,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentScale = ContentScale.Fit,
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { page-- }, enabled = page > 0) { Text(stringResource(R.string.files_preview_previous)) }
                    Text(stringResource(R.string.files_preview_page, page + 1, state.value.pageCount), style = AppType.Subhead)
                    TextButton(onClick = { page++ }, enabled = page + 1 < state.value.pageCount) { Text(stringResource(R.string.files_preview_next)) }
                }
            }
            is WorkspacePreviewResult.Failed -> {
                PreviewFailureText(state.reason)
                TextButton(onClick = onExternal) { Text(stringResource(R.string.files_preview_external)) }
            }
        }
    }
}

@Composable
private fun PreviewFailureText(reason: PreviewFailure) {
    Text(
        stringResource(
            when (reason) {
                PreviewFailure.LIMIT -> R.string.files_preview_limit
                PreviewFailure.CHANGED -> R.string.files_preview_changed
                PreviewFailure.UNSUPPORTED, PreviewFailure.RESTRICTED -> R.string.files_preview_unsupported
                PreviewFailure.UNAVAILABLE -> R.string.files_preview_unavailable
                PreviewFailure.INVALID -> R.string.files_preview_invalid
            },
        ),
        style = AppType.Body,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun OfficeFileDialog(dialog: FilesDialog.Office, onClose: () -> Unit, onExternal: () -> Unit) {
    val preview by produceState<WorkspacePreviewResult<OfficePreview>?>(null, dialog) {
        value = withContext(Dispatchers.IO) {
            previewResult {
                readWorkspaceOffice(
                    WorkspacePreviewSource(
                        checkedFile = { dialog.browser.regularFile(dialog.entry.relativePath) },
                        checkpoint = { if (Thread.currentThread().isInterrupted) throw CancellationException() },
                    ),
                    dialog.format,
                    checkpoint = { if (Thread.currentThread().isInterrupted) throw CancellationException() },
                )
            }
        }
    }
    FullScreenFileDialog(dialog.entry.name, onClose, actions = {
        IconButton(onClick = onClose) { Icon(AppIcons.Close, contentDescription = stringResource(CoreR.string.common_close)) }
    }) {
        when (val state = preview) {
            null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            is WorkspacePreviewResult.Failed -> {
                PreviewFailureText(state.reason)
                TextButton(onClick = onExternal) { Text(stringResource(R.string.files_preview_external)) }
            }
            is WorkspacePreviewResult.Ready -> OfficeContentView(state.value)
        }
    }
}

@Composable
private fun OfficeContentView(preview: OfficePreview) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        Text(stringResource(R.string.files_preview_read_only), style = AppType.Footnote, color = MaterialTheme.colorScheme.onSurfaceVariant)
        when (val content = preview.content) {
            is OfficeContent.Word -> content.blocks.forEach { block ->
                when (block) {
                    is WordBlock.Paragraph -> Text(block.text, style = AppType.Body)
                    is WordBlock.Table -> block.rows.forEach { row -> Text(row.joinToString(" | "), style = AppType.Body) }
                }
            }
            is OfficeContent.Excel -> content.sheets.forEach { sheet ->
                Text(sheet.name, style = AppType.Subhead)
                sheet.rows.forEach { row -> Text("${row.number}: ${row.cells.joinToString(" | ")}", style = AppType.Body) }
            }
            is OfficeContent.PowerPoint -> content.slides.forEachIndexed { index, slide ->
                Text(stringResource(R.string.files_preview_slide, index + 1), style = AppType.Subhead)
                slide.forEach { Text(it, style = AppType.Body) }
            }
        }
        if (preview.truncated) Text(stringResource(R.string.files_preview_truncated), style = AppType.Footnote, color = MaterialTheme.colorScheme.error)
    }
}


@Composable
private fun FileEditorDialog(
    dialog: FilesDialog.Edit,
    busy: Boolean,
    @StringRes error: Int?,
    onCancel: () -> Unit,
    onSave: (String) -> Unit,
) {
    // A draft can be up to 1 MiB; do not put it into the saved-instance-state Bundle.
    var text by remember(dialog) { mutableStateOf(dialog.original) }
    FullScreenFileDialog(dialog.entry.name, { if (!busy) onCancel() }, actions = {
        FileCancelButton(busy, onCancel)
        TextButton(onClick = { onSave(text) }, enabled = !busy) { Text(stringResource(CoreR.string.common_save)) }
    }) {
        if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        FileError(error)
        AppTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.weight(1f).fillMaxWidth(),
            enabled = !busy,
            textStyle = AppType.Body,
            label = { Text(stringResource(R.string.files_content)) },
        )
    }
}

@Composable
private fun FullScreenFileDialog(
    name: String,
    onDismiss: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(Tokens.spaceLg), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f), style = AppType.Headline, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    actions()
                }
                body()
            }
        }
    }
}

@Composable
private fun FileCancelButton(busy: Boolean, onCancel: () -> Unit) {
    TextButton(onClick = onCancel, enabled = !busy) { Text(stringResource(CoreR.string.common_cancel)) }
}

@Composable
private fun FileError(@StringRes error: Int?) {
    if (error != null) Text(stringResource(error), style = AppType.Footnote, color = MaterialTheme.colorScheme.error)
}

private fun decodePreview(file: File): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
    return try {
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    } catch (_: OutOfMemoryError) {
        null
    }
}

private fun fileMime(file: File): String? = MimeTypeMap.getSingleton()
    .getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))

private fun canSniffText(file: File): Boolean {
    val mime = fileMime(file)
    return mime == null || mime.startsWith("text/") || mime == "application/octet-stream"
}

private fun externalFileChooser(context: Context, authority: String, file: File, share: Boolean): Intent {
    val uri = FileProvider.getUriForFile(context, authority, file)
    val mime = fileMime(file) ?: if (fileKind(file) == BrowserFileKind.TEXT) "text/plain" else "*/*"
    val intent = if (share) {
        Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
    } else {
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
    }
    intent.clipData = ClipData.newRawUri(file.name, uri)
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // Let the system chooser handle an empty target list. Package visibility can hide
    // applications from resolveActivity even when Android can hand the file to them.
    return Intent.createChooser(intent, context.getString(if (share) R.string.files_share else R.string.files_open_with))
}
