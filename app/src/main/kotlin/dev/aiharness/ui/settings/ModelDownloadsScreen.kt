package dev.aiharness.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.aiharness.R as AppR
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.AppProgressBar
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.GroupedSectionScope
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.BgeEmbedder
import dev.aiharness.device.DownloadCatalog
import dev.aiharness.device.DownloadState
import dev.aiharness.device.DownloadStatus
import dev.aiharness.device.Qwen4DownloadSources
import dev.aiharness.device.Qwen4MobiModel
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.StorageBudget
import dev.aiharness.device.formatBytes
import dev.aiharness.device.image.LocalImageDownloader
import dev.aiharness.device.image.LocalImagePack
import dev.aiharness.device.image.LocalImageRuntime
import dev.aiharness.ui.device.DeviceUiState
import dev.aiharness.ui.device.DeviceViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
internal class ModelDownloadsViewModel @Inject constructor(
    val speech: SpeechAssets,
    val images: LocalImageDownloader,
    private val imageRuntime: LocalImageRuntime,
    private val embedder: BgeEmbedder,
) : ViewModel() {
    data class ImageStorage(val ready: Boolean, val removable: Boolean)

    val speechStorage = MutableStateFlow<Map<SpeechAssets.ModelPack, SpeechAssets.PackStorage>>(emptyMap())
    val imageStorage = MutableStateFlow<Map<LocalImagePack, ImageStorage>>(emptyMap())
    val errors = MutableStateFlow<Map<String, String>>(emptyMap())
    val deleting = MutableStateFlow(false)

    suspend fun refreshSpeech() { speechStorage.value = speech.packStorage() }

    suspend fun refreshImages() {
        val status = imageRuntime.modelStatus()
        imageStorage.value = LocalImagePack.entries.associateWith { pack ->
            val missing = when (pack) {
                LocalImagePack.BASE -> status?.missingBase
                LocalImagePack.EDIT -> status?.missingEdit
                LocalImagePack.TURBO -> status?.missingTurbo
            }
            ImageStorage(missing?.isEmpty() == true, imageRuntime.packHasFiles(pack))
        }
    }

    fun start(row: ModelDownloadRow) {
        if (deleting.value) return
        errors.value = errors.value - row.id
        try {
            when (row) {
                is ModelDownloadRow.Speech -> speech.startPack(row.pack)
                is ModelDownloadRow.Image -> images.start(setOf(row.pack))
                else -> Unit
            }
        } catch (e: Exception) {
            errors.value = errors.value + (row.id to (e.message ?: e.javaClass.simpleName))
        }
    }

    fun delete(row: ModelDownloadRow) {
        if (!deleting.compareAndSet(false, true)) return
        errors.value = errors.value - row.id
        viewModelScope.launch {
            try {
                when (row) {
                    is ModelDownloadRow.Speech -> {
                        if (row.pack == SpeechAssets.ModelPack.SEMANTIC) {
                            embedder.deleteModel()
                            speech.notifyStorageChanged()
                        } else speech.deletePack(row.pack)
                        refreshSpeech()
                    }
                    is ModelDownloadRow.Image -> {
                        check(!images.running)
                        imageRuntime.deletePack(row.pack)
                        refreshImages()
                    }
                    else -> Unit
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { errors.value = errors.value + (row.id to (e.message ?: e.javaClass.simpleName)) }
            finally { deleting.value = false }
        }
    }
}

@Composable
internal fun ModelDownloadsScreen(
    target: String?,
    device: DeviceViewModel,
    onLocalSettings: () -> Unit,
    vm: ModelDownloadsViewModel = hiltViewModel(),
) {
    val rows = remember { modelDownloadRows() }
    val list = rememberLazyListState()
    val focus = remember(rows, target) { downloadTargetIndex(rows, target) }
    LaunchedEffect(focus) { focus?.let { list.scrollToItem(it) } }

    val deviceState by device.state.collectAsStateWithLifecycle()
    val speechBusy by vm.speech.running.collectAsStateWithLifecycle()
    val ocr by vm.speech.ocrProgress.collectAsStateWithLifecycle()
    val imageState by vm.images.state.collectAsStateWithLifecycle()
    val imagePacks by vm.images.activePacks.collectAsStateWithLifecycle()
    val speechStorage by vm.speechStorage.collectAsStateWithLifecycle()
    val imageStorage by vm.imageStorage.collectAsStateWithLifecycle()
    val deleting by vm.deleting.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()
    val ocrBusy = ocr is dev.aiharness.device.StreamingSpeechDownload.Downloading
    LaunchedEffect(speechBusy, ocrBusy) { if (!speechBusy && !ocrBusy) vm.refreshSpeech() }
    LaunchedEffect(imageState.active) { if (!imageState.active) vm.refreshImages() }

    val context = LocalContext.current
    var pendingStart by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var qwen4Dialog by rememberSaveable { mutableStateOf<Qwen4DownloadDialog?>(null) }
    fun start(row: ModelDownloadRow) {
        when (row) {
            is ModelDownloadRow.Chat, is ModelDownloadRow.VisionProjector -> device.startDownload(row.id)
            else -> vm.start(row)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        rows.firstOrNull { it.id == pendingStart }?.let(::start)
        pendingStart = null
    }
    fun request(row: ModelDownloadRow) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            pendingStart = row.id
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else start(row)
    }

    val catalog = remember(rows) { DownloadCatalog.entries.associateBy { it.id } }
    val projectors = remember(rows) { DownloadCatalog.visionProjectors.associateBy { it.download.id } }
    val recommendation = DownloadCatalog.recommendedFor(deviceState.totalMemMb)
    val chatDownloadBusy = deviceState.busy || deviceState.download.active || deviceState.qwen4Download.active
    val deleteActions = rememberUpdatedState<(ModelDownloadRow) -> Unit> { row ->
        if (row is ModelDownloadRow.Chat) {
            val model = catalog.getValue(row.catalogId)
            deviceState.models.firstOrNull { sameChatModel(model.fileName, it.name) }?.let { device.deleteModel(it.name) }
            val partial = StorageBudget.partialName(model.fileName)
            if (deviceState.partials.any { it.name == partial }) device.clearPartial(partial)
        } else if (row is ModelDownloadRow.VisionProjector) {
            val entry = projectors.getValue(row.id).download
            val hasPart = deviceState.partials.any { it.name == StorageBudget.partialName(entry.fileName) }
            device.deleteVisionProjector(row.id, clearPart = hasPart)
        } else vm.delete(row)
    }
    GroupedList(state = list) {
        items(rows, key = { it.id }) { row ->
            val highlighted = focus?.let { rows[it].id } == row.id
            when (row) {
                is ModelDownloadRow.Header -> Text(stringResource(row.group), style = AppType.Headline)
                is ModelDownloadRow.Chat -> {
                    val model = catalog.getValue(row.catalogId)
                    val ready = deviceState.models.any { sameChatModel(model.fileName, it.name) }
                    val partial = deviceState.partials.firstOrNull { it.name == StorageBudget.partialName(model.fileName) }?.sizeBytes ?: 0
                    val transfer = deviceState.download.takeIf { it.modelId == row.id } ?: DownloadState()
                    val space = StorageBudget.check(deviceState.storageFreeBytes, (model.sizeBytes - partial).coerceAtLeast(0))
                    val lowSpace = !ready && !space.ok && model.sizeBytes > 0
                    val hint = listOfNotNull(
                        stringResource(R.string.device_download_min_ram, model.minRamGb),
                        stringResource(R.string.device_download_recommended).takeIf { model.id == recommendation?.id },
                        stringResource(R.string.device_download_lab).takeIf { model.lab },
                        stringResource(R.string.device_download_cached, formatBytes(partial)).takeIf { partial > 0 },
                    ).joinToString(" · ")
                    DownloadCard(model.displayName, model.sizeBytes, highlighted, ready, transfer,
                        canStart = !chatDownloadBusy && !lowSpace,
                        canDelete = !chatDownloadBusy && (ready || partial > 0),
                        error = if (lowSpace) stringResource(R.string.device_storage_low, formatBytes(space.missingBytes),
                            formatBytes(space.availableBytes)) else null, hint = hint,
                        onStart = { request(row) }, onCancel = device::cancelDownload, onDelete = { pendingDelete = row.id })
                }
                is ModelDownloadRow.VisionProjector -> {
                    val projector = projectors.getValue(row.id).download
                    val ready = row.id in deviceState.installedVisionProjectors
                    val partialName = StorageBudget.partialName(projector.fileName)
                    val partial = deviceState.partials.firstOrNull { it.name == partialName }?.sizeBytes ?: 0
                    val transfer = deviceState.download.takeIf { it.modelId == row.id } ?: DownloadState()
                    val space = StorageBudget.check(deviceState.storageFreeBytes, (projector.sizeBytes - partial).coerceAtLeast(0))
                    val lowSpace = !ready && !space.ok
                    DownloadCard(
                        name = projector.displayName,
                        bytes = projector.sizeBytes,
                        highlighted = highlighted,
                        ready = ready,
                        transfer = transfer,
                        canStart = !chatDownloadBusy && !lowSpace,
                        canDelete = !chatDownloadBusy && (ready || partial > 0),
                        error = if (lowSpace) stringResource(R.string.device_storage_low, formatBytes(space.missingBytes),
                            formatBytes(space.availableBytes)) else null,
                        hint = stringResource(R.string.device_download_cached, formatBytes(partial)).takeIf { partial > 0 },
                        onStart = { request(row) },
                        onCancel = device::cancelDownload,
                        onDelete = { pendingDelete = row.id },
                    )
                }
                ModelDownloadRow.Qwen4 -> Qwen4DownloadCard(
                    state = deviceState,
                    highlighted = highlighted,
                    busy = chatDownloadBusy,
                    onDialog = { qwen4Dialog = it },
                    onCancel = device::cancelQwen4Download,
                    onLocalSettings = onLocalSettings,
                )
                is ModelDownloadRow.Speech -> {
                    val flow = remember(vm, row.pack) { vm.speech.packStatus(row.pack) }
                    val status by flow.collectAsStateWithLifecycle()
                    val storage = speechStorage[row.pack]
                    val engineBusy = if (row.pack == SpeechAssets.ModelPack.OCR) ocrBusy else speechBusy
                    val hint = when {
                        storage?.bundled == true -> stringResource(R.string.s7_bundled)
                        row.pack == SpeechAssets.ModelPack.VAD -> stringResource(R.string.s7_shared_vad)
                        else -> null
                    }
                    DownloadCard(stringResource(row.name), storage?.bytes ?: 0, highlighted, storage?.ready == true,
                        status.asDownloadState(row.id), !engineBusy && !deleting && (storage?.bytes ?: 0L) > 0,
                        !engineBusy && !deleting && storage?.removable == true, errors[row.id], hint,
                        { request(row) }, { vm.speech.cancelPack(row.pack) }, { pendingDelete = row.id })
                }
                is ModelDownloadRow.Image -> {
                    val storage = imageStorage[row.pack]
                    DownloadCard(stringResource(row.name), LocalImageDownloader.bytes(row.pack), highlighted, storage?.ready == true,
                        imageState.takeIf { row.pack in imagePacks } ?: DownloadState(),
                        !imageState.active && !deleting, !imageState.active && !deleting && storage?.removable == true,
                        errors[row.id], stringResource(R.string.s7_image_needs_base).takeIf { row.pack != LocalImagePack.BASE },
                        { request(row) }, vm.images::cancel, { pendingDelete = row.id })
                }
            }
        }
        item("manage-chat") { GroupedSection { row { NavRow(stringResource(R.string.s7_local_chat_settings), onClick = onLocalSettings) } } }
        deviceState.error?.let { error -> item("device-error") { Text(error, color = MaterialTheme.colorScheme.error) } }
    }

    rows.firstOrNull { it.id == pendingDelete }?.let { row ->
        val name = when (row) {
            is ModelDownloadRow.Chat -> catalog.getValue(row.catalogId).displayName
            is ModelDownloadRow.VisionProjector -> projectors.getValue(row.id).download.displayName
            is ModelDownloadRow.Image -> stringResource(row.name)
            is ModelDownloadRow.Speech -> stringResource(row.name)
            ModelDownloadRow.Qwen4, is ModelDownloadRow.Header -> ""
        }
        AlertDialog(onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.device_delete_confirm_title)) },
            text = { Text(stringResource(R.string.s7_delete_message, name)) },
            confirmButton = { TextButton(onClick = { pendingDelete = null; deleteActions.value(row) }) { Text(stringResource(R.string.device_delete)) } },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.common_cancel)) } })
    }
    qwen4Dialog?.let { action ->
        Qwen4DownloadConfirmation(
            action = action,
            enabled = !chatDownloadBusy,
            onDismiss = { qwen4Dialog = null },
        ) { customRoot ->
            qwen4Dialog = null
            when (action) {
                Qwen4DownloadDialog.DEFAULT, Qwen4DownloadDialog.CUSTOM -> device.startQwen4Download(customRoot)
                Qwen4DownloadDialog.DELETE_MODEL -> device.deleteModel(Qwen4MobiModel.NAME)
                Qwen4DownloadDialog.DELETE_PARTIAL -> device.clearQwen4Partial()
            }
        }
    }
}

private enum class Qwen4DownloadDialog { DEFAULT, CUSTOM, DELETE_MODEL, DELETE_PARTIAL }

@Composable
private fun Qwen4DownloadCard(
    state: DeviceUiState,
    highlighted: Boolean,
    busy: Boolean,
    onDialog: (Qwen4DownloadDialog) -> Unit,
    onCancel: () -> Unit,
    onLocalSettings: () -> Unit,
) {
    val model = state.models.firstOrNull { it.name == Qwen4MobiModel.NAME }
    val ready = model?.ready == true
    val transfer = state.qwen4Download
    val runtime = state.qwen4Runtime
    val space = state.qwen4DownloadSpace
    val installedStatus = when {
        model == null || ready -> null
        runtime?.error != null -> stringResource(AppR.string.qwen4_download_unavailable)
        else -> stringResource(AppR.string.qwen4_download_repair)
    }
    val missingBytes = space?.let { it.requiredFreeBytes - it.availableBytes } ?: 0L
    val canStart = !busy && model == null && runtime != null && runtime.error == null && missingBytes <= 0L
    val error = when {
        transfer.active || ready || runtime?.error != null -> null
        missingBytes > 0L && space != null -> stringResource(
            R.string.device_storage_low, formatBytes(missingBytes), formatBytes(space.availableBytes),
        )
        else -> state.qwen4DownloadError
    }
    val sources = Qwen4DownloadSources.DEFAULT
    val sourceNames = listOfNotNull(
        stringResource(AppR.string.qwen4_source_modelscope).takeIf { sources.modelScope != null },
        "hf-mirror.com".takeIf { sources.hfMirror != null },
        "huggingface.co".takeIf { sources.huggingFace != null },
    )
    val support = stringResource(AppR.string.qwen4_runtime_requirements)
    val hint = buildList {
        add(support)
        if (sourceNames.isNotEmpty()) add(stringResource(AppR.string.qwen4_builtin_sources, sourceNames.joinToString(" → ")))
        if (!ready && !transfer.active && (space?.cachedBytes ?: 0L) > 0L && space != null) {
            add(stringResource(R.string.device_download_cached, formatBytes(space.cachedBytes)))
        }
    }.joinToString("\n")
    DownloadCard(
        name = Qwen4MobiModel.DISPLAY_NAME,
        bytes = 0L,
        highlighted = highlighted,
        ready = ready,
        transfer = transfer,
        canStart = canStart && state.qwen4DownloadError == null,
        canDelete = !busy && model != null,
        error = error,
        hint = hint,
        onStart = { onDialog(Qwen4DownloadDialog.DEFAULT) },
        onCancel = onCancel,
        onDelete = { onDialog(Qwen4DownloadDialog.DELETE_MODEL) },
        sizeLabel = stringResource(AppR.string.qwen4_download_size),
        statusLabel = installedStatus,
        startLabel = stringResource(if (state.qwen4HasPartial) AppR.string.qwen4_resume_download else R.string.device_download_button),
        showStart = model == null,
        showTransferRate = false,
        extraRows = {
            row { Text(qwen4RuntimeStatus(runtime), Modifier.padding(Tokens.spaceLg), style = AppType.Footnote) }
            if (model == null && !transfer.active) {
                row {
                    SettingsAction(stringResource(AppR.string.qwen4_custom_source), canStart) {
                        onDialog(Qwen4DownloadDialog.CUSTOM)
                    }
                }
            }
            if (state.qwen4HasPartial && !transfer.active) {
                row {
                    SettingsAction(stringResource(AppR.string.qwen4_clear_partial), !busy) {
                        onDialog(Qwen4DownloadDialog.DELETE_PARTIAL)
                    }
                }
            }
            row { NavRow(stringResource(R.string.s7_local_chat_settings), onClick = onLocalSettings) }
        },
    )
}

@Composable
private fun Qwen4DownloadConfirmation(
    action: Qwen4DownloadDialog,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit,
) {
    val custom = action == Qwen4DownloadDialog.CUSTOM
    val deleting = action == Qwen4DownloadDialog.DELETE_MODEL || action == Qwen4DownloadDialog.DELETE_PARTIAL
    var text by remember { mutableStateOf("") }
    val root = text.trim()
    val valid = !custom || (root.isNotEmpty() && remember(root) {
        runCatching { Qwen4DownloadSources(modelScope = root).roots() }.isSuccess
    })
    val title = when (action) {
        Qwen4DownloadDialog.DEFAULT -> AppR.string.qwen4_download_title
        Qwen4DownloadDialog.CUSTOM -> AppR.string.qwen4_custom_source
        Qwen4DownloadDialog.DELETE_MODEL -> R.string.device_delete_confirm_title
        Qwen4DownloadDialog.DELETE_PARTIAL -> AppR.string.qwen4_clear_partial
    }
    val message = when (action) {
        Qwen4DownloadDialog.DEFAULT, Qwen4DownloadDialog.CUSTOM -> stringResource(
            AppR.string.qwen4_confirm_download, stringResource(AppR.string.qwen4_download_size),
        )
        Qwen4DownloadDialog.DELETE_MODEL -> stringResource(
            R.string.device_delete_confirm_message, Qwen4MobiModel.DISPLAY_NAME,
            stringResource(AppR.string.qwen4_download_size),
        )
        Qwen4DownloadDialog.DELETE_PARTIAL -> stringResource(AppR.string.qwen4_confirm_clear_partial)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                Text(message)
                if (custom) {
                    Text(stringResource(AppR.string.qwen4_custom_source_hint), style = AppType.Footnote)
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(AppR.string.qwen4_custom_root)) },
                        isError = text.isNotBlank() && !valid,
                        singleLine = true,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = enabled && valid, onClick = { onConfirm(root.takeIf { custom }) }) {
                Text(stringResource(if (deleting) R.string.device_delete else R.string.device_download_button))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadCard(
    name: String, bytes: Long, highlighted: Boolean, ready: Boolean, transfer: DownloadState,
    canStart: Boolean, canDelete: Boolean, error: String?, hint: String?,
    onStart: () -> Unit, onCancel: () -> Unit, onDelete: () -> Unit,
    sizeLabel: String? = null,
    statusLabel: String? = null,
    startLabel: String? = null,
    showStart: Boolean = true,
    showTransferRate: Boolean = true,
    extraRows: GroupedSectionScope.() -> Unit = {},
) {
    val status = when {
        transfer.status == DownloadStatus.PREPARING -> R.string.device_download_preparing
        transfer.status == DownloadStatus.VERIFYING -> R.string.device_download_verifying
        transfer.status == DownloadStatus.DOWNLOADING -> R.string.s7_downloading
        ready -> R.string.s7_ready
        transfer.status == DownloadStatus.FAILED -> R.string.device_download_failed
        transfer.status == DownloadStatus.CANCELLED -> R.string.device_download_cancelled
        else -> R.string.s7_not_ready
    }
    val message = error ?: transfer.message?.takeIf { transfer.status == DownloadStatus.FAILED && !ready }
    val size = sizeLabel ?: if (bytes > 0) formatBytes(bytes) else stringResource(R.string.s7_unknown)
    val colors = AppTheme.extendedColors
    val scheme = MaterialTheme.colorScheme
    val containerColor = if (ready && !transfer.active) colors.modelReadyContainer else colors.modelPendingContainer
    GroupedSection(footer = hint, containerColor = containerColor) {
        row {
            Column(Modifier.fillMaxWidth().padding(Tokens.spaceLg)) {
                Text(name, style = AppType.Headline, color = if (highlighted) scheme.primary else scheme.onSurface)
                Text("$size · ${statusLabel ?: stringResource(status)}", style = AppType.Body, color = scheme.onSurface)
                if (transfer.active) {
                    val progress = transfer.transferProgress()
                    AppProgressBar(progress.fraction, Modifier.fillMaxWidth().padding(vertical = Tokens.spaceSm))
                    val percent = progress.percent
                    if (showTransferRate) {
                        val speed = if (transfer.bytesPerSec > 0) stringResource(R.string.s7_transfer_speed, transfer.bytesPerSec / 1_000_000.0)
                            else stringResource(R.string.s7_unknown)
                        val eta = progress.secondsLeft?.let { seconds ->
                            if (seconds >= 60) stringResource(R.string.s7_minutes, (seconds + 59) / 60)
                            else stringResource(R.string.s7_seconds, seconds)
                        } ?: stringResource(R.string.s7_unknown)
                        Text(stringResource(R.string.s7_transfer_stats, percent?.let { "$it%" } ?: stringResource(R.string.s7_unknown), speed, eta), style = AppType.Body, color = scheme.onSurface)
                    } else if (percent != null) {
                        Text(
                            stringResource(
                                AppR.string.qwen4_transfer_stats,
                                formatBytes(transfer.downloadedBytes), formatBytes(transfer.totalBytes), percent,
                            ),
                            style = AppType.Body,
                            color = scheme.onSurface,
                        )
                    }
                }
                message?.let { Text(it, color = scheme.error, style = AppType.Body) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                    if (transfer.active) TextButton(onClick = onCancel) { Text(stringResource(R.string.device_download_cancel)) }
                    else {
                        if (!ready && showStart) Button(enabled = canStart, onClick = onStart) {
                            Text(startLabel ?: stringResource(R.string.device_download_button))
                        }
                        if (canDelete) Button(
                            onClick = onDelete,
                            colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError),
                        ) { Text(stringResource(R.string.device_delete)) }
                    }
                }
            }
        }
        extraRows()
    }
}

internal fun sameChatModel(fileName: String, installed: String) =
    fileName.equals(installed, ignoreCase = true) || (fileName.startsWith("Qwen3.5", ignoreCase = true) &&
        fileName.lowercase().filter(Char::isLetterOrDigit) == installed.lowercase().filter(Char::isLetterOrDigit))
