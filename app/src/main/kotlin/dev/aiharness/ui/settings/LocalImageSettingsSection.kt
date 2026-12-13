package dev.aiharness.ui.settings

import android.content.Intent
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.AppProgressBar
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSwitchRow
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.MediaServiceStore
import dev.aiharness.device.image.LocalImagePack
import dev.aiharness.device.image.LocalImageRuntime
import dev.aiharness.device.image.labelRes
import dev.aiharness.engine.image.*
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@HiltViewModel
internal class LocalImageSettingsViewModel @Inject constructor(
    val runtime: LocalImageRuntime,
    private val onlineStore: MediaServiceStore,
    val downloader: dev.aiharness.device.image.LocalImageDownloader,
) : ViewModel() {
    val jobs = flow { emitAll(withContext(Dispatchers.IO) { runtime.jobs.jobs }) }
    val status = MutableStateFlow<ModelStatus?>(null)
    val online = MutableStateFlow<List<JsonObject>>(emptyList())
    val working = MutableStateFlow(false)
    val progress = MutableStateFlow<ImportProgress?>(null)
    val error = MutableStateFlow<Int?>(null)
    private var operation: Job? = null

    init { refresh(); reloadGallery() }
    fun refresh() = action { status.value = runtime.modelStatus() }
    fun reloadGallery() { viewModelScope.launch { online.value = onlineStore.tasks() } }
    fun import(tree: android.net.Uri) = action {
        runtime.importTree(tree) { progress.value = it }
        status.value = runtime.modelStatus()
    }
    fun cancelImport() { operation?.cancel() }
    fun cancel(id: String) { viewModelScope.launch(Dispatchers.IO) { runtime.jobs.cancel(id) } }
    fun submit(request: ImageRequest) = action { runtime.submit(request) }

    private fun action(block: suspend () -> Unit) {
        if (working.value) return
        working.value = true
        error.value = null
        operation = viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: ImageFailure) { error.value = e.code.labelRes() }
            catch (e: ImportFailure) {
                error.value = when (e.code) {
                    ImportError.INVALID_FILES -> R.string.local_image_error_import
                    ImportError.NO_SPACE -> R.string.local_image_error_space
                    ImportError.IO -> R.string.local_image_error_storage
                }
            }
            catch (_: Exception) { error.value = R.string.local_image_error_storage }
            finally { progress.value = null; working.value = false }
        }
    }
}

@Composable
internal fun LocalImageSettingsSection(onNavigate: (String) -> Unit, vm: LocalImageSettingsViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val download by vm.downloader.state.collectAsStateWithLifecycle()
    val jobs by vm.jobs.collectAsStateWithLifecycle(emptyList())
    val status by vm.status.collectAsStateWithLifecycle()
    val working by vm.working.collectAsStateWithLifecycle()
    val progress by vm.progress.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val online by vm.online.collectAsStateWithLifecycle()
    val openTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree -> tree?.let(vm::import) }
    var editing by remember { mutableStateOf<Boolean?>(null) }
    var gallery by remember { mutableStateOf(false) }
    val downloading = download.status in setOf(dev.aiharness.device.DownloadStatus.PREPARING,
        dev.aiharness.device.DownloadStatus.DOWNLOADING, dev.aiharness.device.DownloadStatus.VERIFYING)
    LaunchedEffect(download.status) { if (download.status == dev.aiharness.device.DownloadStatus.COMPLETED) vm.refresh() }
    val busy = working || downloading || jobs.any { !it.state.terminal }
    val sizeLabel = Formatter.formatFileSize(context, status?.bytes ?: 0L)
    GroupedSection(stringResource(R.string.local_image_model_status, sizeLabel), stringResource(R.string.local_image_source)) {
        row { InfoRow(stringResource(if (status?.baseReady == true) R.string.local_image_base_ready else R.string.local_image_error_model),
            listOfNotNull(
                stringResource(R.string.local_image_edit_ready).takeIf { status?.editReady == true },
                stringResource(R.string.local_image_turbo_ready).takeIf { status?.turboReady == true },
            ).joinToString(" · "), titleIcon = { ModelReadinessIcon(status?.baseReady == true) }) }
        row { ModelDownloadLink(LocalImagePack.BASE.target, onNavigate, stringResource(R.string.s7_model_image_base), status?.baseReady == true) }
        row { ModelDownloadLink(LocalImagePack.EDIT.target, onNavigate, stringResource(R.string.s7_model_image_edit), status?.missingEdit?.isEmpty() == true) }
        row { ModelDownloadLink(LocalImagePack.TURBO.target, onNavigate, stringResource(R.string.s7_model_image_turbo), status?.missingTurbo?.isEmpty() == true) }
        row { SettingsAction(stringResource(R.string.local_image_import), !busy) { openTree.launch(null) } }
        progress?.let { item -> row {
            Column(Modifier.fillMaxWidth().padding(Tokens.spaceLg)) {
                AppProgressBar((item.copied.toDouble() / item.total).toFloat(), Modifier.fillMaxWidth())
                Text(stringResource(R.string.local_image_import_progress, Formatter.formatFileSize(context, item.copied), Formatter.formatFileSize(context, item.total)))
                TextButton(onClick = vm::cancelImport) { Text(stringResource(R.string.local_image_cancel)) }
            }
        } }
    }
    GroupedSection(footer = stringResource(R.string.local_image_sizes)) {
        row { SettingsAction(stringResource(R.string.local_image_generate), !busy && status?.baseReady == true) { editing = false } }
        row { SettingsAction(stringResource(R.string.local_image_edit), !busy && status?.editReady == true) { editing = true } }
        error?.let { row { Text(stringResource(it), Modifier.padding(Tokens.spaceLg), color = MaterialTheme.colorScheme.error) } }
    }
    GroupedSection(stringResource(R.string.local_image_tasks)) {
        row { SettingsAction(stringResource(R.string.local_image_gallery_open)) { vm.reloadGallery(); gallery = true } }
        jobs.take(30).forEach { job -> row {
            Column(Modifier.fillMaxWidth().padding(Tokens.spaceLg), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                val state = stringResource(job.state.labelRes())
                val phase = stringResource(job.progress.phase.labelRes())
                Text("$state · ${job.id.take(8)}")
                if (!job.state.terminal || job.state == JobState.INTERRUPTED) {
                    Text(if (job.progress.step > 0) stringResource(R.string.local_image_step, phase, job.progress.step, job.steps) else phase)
                }
                if (job.state == JobState.RUNNING) AppProgressBar(
                    (job.progress.step.toFloat() / job.steps).takeIf { job.progress.step > 0 }, Modifier.fillMaxWidth())
                if (job.cancelRequested && !job.state.terminal) Text(stringResource(R.string.local_image_cancelling))
                else if (!job.state.terminal) TextButton(onClick = { vm.cancel(job.id) }) { Text(stringResource(R.string.local_image_cancel)) }
                if (job.state == JobState.FAILED) job.error?.let { Text(stringResource(it.labelRes())) }
            }
        } }
    }
    if (gallery) AppSheet(onDismissRequest = { gallery = false }, title = stringResource(R.string.local_image_gallery)) {
        Column(Modifier.verticalScroll(rememberScrollState())) { SharedImageGallery(jobs, vm.runtime, online) }
    }
    editing?.let { edit -> ImageRequestSheet(edit, status?.turboReady == true, { editing = null }) { request ->
        editing = null; vm.submit(request)
    } }
}

@Composable
private fun ImageRequestSheet(edit: Boolean, allowTurbo: Boolean, close: () -> Unit, submit: (ImageRequest) -> Unit) {
    var prompt by remember { mutableStateOf("") }
    var refs by remember { mutableStateOf("") }
    var ratio by remember { mutableStateOf(if (edit) ImageRatio.REFERENCE else ImageRatio.SQUARE) }
    var tier by remember { mutableStateOf(ImageTier.TINY) }
    var turbo by remember { mutableStateOf(allowTurbo) }
    var steps by remember { mutableStateOf("20") }
    var seed by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    AppSheet(onDismissRequest = close, title = stringResource(if (edit) R.string.local_image_edit else R.string.local_image_generate)) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
            @Composable fun field(value: String, set: (String) -> Unit, label: Int, single: Boolean = true) {
                OutlinedTextField(value, set, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(label)) }, singleLine = single)
            }
            field(prompt, { prompt = it.take(4000) }, R.string.local_image_prompt, false)
            if (edit) field(refs, { refs = it.take(2048) }, R.string.local_image_references, false)
            else ImageOption(R.string.local_image_ratio, ratio, ImageRatio.entries.filter { it != ImageRatio.REFERENCE }, { it.wire }) { ratio = it }
            ImageOption(R.string.local_image_tier, tier, ImageTier.entries.filter { !edit || it != ImageTier.PICO }, { it.name }) { tier = it }
            if (allowTurbo) GroupedSwitchRow(stringResource(R.string.local_image_turbo), turbo, { turbo = it })
            if (!turbo) field(steps, { steps = it.take(2) }, R.string.local_image_steps)
            field(seed, { seed = it.take(10) }, R.string.local_image_seed)
            if (invalid) Text(stringResource(R.string.local_image_error_invalid), color = MaterialTheme.colorScheme.error)
            Button(onClick = {
                val request = runCatching {
                    ImageRequest.parse(prompt, ratio.wire, tier.name, if (turbo) 6 else steps.toInt(),
                        seed.takeIf(String::isNotBlank)?.toInt(), turbo,
                        if (edit) refs.lineSequence().map(String::trim).filter(String::isNotBlank).toList().also { require(it.isNotEmpty()) } else emptyList())
                }.getOrNull()
                if (request == null) invalid = true else submit(request)
            }) { Text(stringResource(if (edit) R.string.local_image_edit else R.string.local_image_generate)) }
        }
    }
}

@Composable
private fun <T> ImageOption(label: Int, selected: T, options: List<T>, name: (T) -> String, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text("${stringResource(label)} · ${name(selected)}") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { item -> DropdownMenuItem(text = { Text(name(item)) }, onClick = { open = false; choose(item) }) }
        }
    }
}

/** Same saved-results gallery for both settings entry points; this reads local files only. */
@Composable
internal fun SharedImageGallery(jobs: List<ImageJob>, runtime: LocalImageRuntime, online: List<JsonObject>) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    val rows by produceState<List<Pair<File, Boolean>>?>(null, jobs, online) {
        value = withContext(Dispatchers.IO) {
            val local = jobs.filter { it.state == JobState.COMPLETED }.map { runtime.jobs.output(it.id) to true }
            val root = File(context.filesDir, "agent-files/generated").canonicalFile
            val cloud = online.flatMap { task ->
                val mode = (task["mode"] as? JsonPrimitive)?.contentOrNull
                if (mode !in setOf("t2i", "i2i")) emptyList()
                else (task["downloads"] as? JsonArray).orEmpty().mapNotNull { row ->
                    val path = ((row as? JsonObject)?.get("path") as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                    val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return@mapNotNull null
                    if (!dev.aiharness.agent.SafeFileSystem.contains(root, file)) null else file to false
                }
            }
            (local + cloud).distinctBy { it.first }.filter { it.first.isFile }.sortedByDescending { it.first.lastModified() }.take(50)
        }
    }
    GroupedSection(stringResource(R.string.local_image_gallery)) {
        if (rows?.isEmpty() == true) row {
            Text(stringResource(R.string.local_image_gallery_empty), Modifier.padding(Tokens.spaceLg))
        }
        rows.orEmpty().forEach { (file, local) -> row {
            Row(Modifier.fillMaxWidth().padding(Tokens.spaceSm), horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                SuggestionChip(onClick = {}, label = { Text(stringResource(if (local) R.string.local_image_route_local else R.string.local_image_route_online)) }, enabled = false)
                Text(file.name, Modifier.weight(1f), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                TextButton(onClick = {
                    failed = runCatching {
                        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
                        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }.isFailure
                }) { Text(stringResource(R.string.local_image_open_result)) }
            }
        } }
        if (failed) row { Text(stringResource(R.string.local_image_error_storage), Modifier.padding(Tokens.spaceLg)) }
    }
}
