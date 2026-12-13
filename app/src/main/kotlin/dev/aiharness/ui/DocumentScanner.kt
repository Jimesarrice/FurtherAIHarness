package dev.aiharness.ui

import android.content.ClipData
import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.R
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.device.*
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
internal class ManualScanDependencies @Inject constructor(val scanner: ManualDocumentScan) : ViewModel()

@Composable
internal fun rememberDocumentScanLauncher(): ((File) -> Unit) -> Unit {
    var result by remember { mutableStateOf<((File) -> Unit)?>(null) }
    result?.let { onSaved -> DocumentScanner(onDismiss = { result = null }, onSaved = onSaved) }
    return { onSaved -> result = onSaved }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DocumentScanner(
    onDismiss: () -> Unit,
    onSaved: (File) -> Unit,
    dependencies: ManualScanDependencies = hiltViewModel(),
) {
    val context = LocalContext.current
    val scanner = dependencies.scanner
    val scope = rememberCoroutineScope()
    var scratch by remember { mutableStateOf<File?>(null) }
    val pages = remember { mutableStateListOf<CapturedScanPage>() }
    var request by remember { mutableStateOf<DocScanBroker.Request?>(null) }
    var mode by remember { mutableStateOf(ScanEnhance.COLOR) }
    var busy by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<SavedScan?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }

    fun takePage() {
        if (busy || pages.size >= 20 || saved != null) return
        busy = true
        error = null
        scope.launch {
            try {
                val directory = scratch ?: scanner.scratchDirectory().also { dir ->
                    // Disposal cancels work; remove inputs only after it has released them.
                    scope.coroutineContext[Job]?.invokeOnCompletion { dir.deleteRecursively() }
                    scratch = dir
                }
                scanner.capture(directory, pages.size + 1, mode) { current ->
                    withContext(Dispatchers.Main) {
                        request = current
                        try { current.answer.await() } finally { request = null }
                    }
                }?.let { page -> pages.add(page); mode = page.enhance }
            } catch (e: CancellationException) { throw e }
            catch (_: ScanAborted) { /* System camera was closed. Keep earlier pages. */ }
            catch (_: Exception) { error = R.string.s7_scan_capture_error }
            finally { busy = false }
        }
    }

    fun save() {
        if (busy || pages.isEmpty() || saved != null) return
        busy = true
        error = null
        scope.launch {
            try {
                val output = scanner.save(pages.toList())
                saved = output
                onSaved(output.file)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = R.string.s7_scan_save_error }
            finally { busy = false }
        }
    }

    LaunchedEffect(Unit) { takePage() }
    Dialog(onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.s7_scan_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    IconButton(onClick = onDismiss, enabled = !busy) {
                        Icon(AppIcons.Close, stringResource(CoreR.string.common_close))
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                val output = saved
                if (output != null) {
                    Text(stringResource(R.string.s7_scan_saved, output.file.name))
                    Text(stringResource(R.string.s7_scan_text_pages, output.searchablePages, output.totalPages))
                    if (output.partialText) Text(stringResource(R.string.s7_scan_partial_text))
                    Button(onClick = {
                        try {
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", output.file)
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "application/pdf"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                clipData = ClipData.newRawUri(output.file.name, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(send, null))
                        } catch (_: Exception) { error = R.string.s7_scan_share_error }
                    }) { Text(stringResource(R.string.s7_scan_share)) }
                } else {
                    if (pages.isEmpty()) Text(stringResource(R.string.s7_scan_empty))
                    LazyColumn(Modifier.weight(1f)) {
                        itemsIndexed(pages, key = { _, page -> page.image.name }) { index, page ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                val thumbnail = remember(page) {
                                    BitmapFactory.decodeByteArray(page.thumbnail, 0, page.thumbnail.size)?.asImageBitmap()
                                }
                                if (thumbnail != null) Image(thumbnail, contentDescription = null, Modifier.size(40.dp, 52.dp))
                                Text(stringResource(R.string.s7_scan_page, index + 1),
                                    Modifier.weight(1f).padding(start = 8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                IconButton(onClick = { pages.add(index - 1, pages.removeAt(index)) }, enabled = !busy && index > 0) {
                                    Icon(AppIcons.ChevronUp, stringResource(R.string.s7_scan_move_up))
                                }
                                IconButton(onClick = { pages.add(index + 1, pages.removeAt(index)) }, enabled = !busy && index < pages.lastIndex) {
                                    Icon(AppIcons.ChevronDown, stringResource(R.string.s7_scan_move_down))
                                }
                                IconButton(onClick = { pages.removeAt(index); page.image.delete() }, enabled = !busy) {
                                    Icon(AppIcons.Delete, stringResource(R.string.s7_scan_delete))
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = ::takePage, enabled = !busy && pages.size < 20) {
                            Text(stringResource(R.string.s7_scan_add_page))
                        }
                        Button(onClick = ::save, enabled = !busy && pages.isNotEmpty()) {
                            Text(stringResource(R.string.s7_scan_save))
                        }
                    }
                }
            }
        }
    }
    request?.let { current -> key(current.id) {
        ReviewScanPage(current, { current.answer.complete(null) }, { current.answer.complete(it) }, R.string.s7_scan_keep_page)
    } }
}
