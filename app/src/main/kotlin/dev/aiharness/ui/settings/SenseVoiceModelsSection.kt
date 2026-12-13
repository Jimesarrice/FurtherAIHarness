package dev.aiharness.ui.settings

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.R
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.StreamingSpeechDownload
import java.text.NumberFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class ModelAction { Download, Delete }

@Composable
internal fun SenseVoiceModelsSection(assets: SpeechAssets) {
    val size = remember(assets) { assets.senseVoiceBytes() }
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val running by assets.running.collectAsStateWithLifecycle()
    val download by assets.senseVoiceDownload.collectAsStateWithLifecycle()
    val progress = download as? StreamingSpeechDownload.Downloading
    var visit by remember(owner) { mutableStateOf<Any?>(null) }
    var confirm by remember(owner) { mutableStateOf<ModelAction?>(null) }
    var deleting by remember(assets) { mutableStateOf(false) }
    var deleteFailed by remember(assets) { mutableStateOf(false) }
    LifecycleResumeEffect(owner, lifecycleOwner = owner) {
        visit = Any()
        onPauseOrDispose { visit = null; confirm = null }
    }
    val settled = progress == null && !running && !deleting
    var ready by remember(assets, visit, settled, download.takeIf { settled }) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(assets, visit, settled, download.takeIf { settled }) {
        if (size != null && visit != null && settled) ready = assets.senseVoiceReady(withVad = true)
    }
    fun foreground() = visit != null && owner.lifecycle.currentState == Lifecycle.State.RESUMED
    fun canActNow() = size != null && foreground() && !deleting && !assets.running.value &&
        assets.senseVoiceDownload.value !is StreamingSpeechDownload.Downloading

    val sizeLabel = size?.let {
        val format = NumberFormat.getNumberInstance(LocalConfiguration.current.locales[0]).apply {
            maximumFractionDigits = 1
        }
        stringResource(R.string.sensevoice_models_size, format.format(it / 1_000_000.0))
    }
    val status = when {
        size == null -> stringResource(R.string.sensevoice_models_missing)
        progress != null -> stringResource(R.string.sensevoice_models_downloading, progress.filesDone, progress.filesTotal)
        !settled -> stringResource(R.string.sensevoice_models_busy)
        deleteFailed -> stringResource(R.string.sensevoice_models_delete_failed)
        ready == null -> stringResource(R.string.sensevoice_models_checking)
        ready == true -> stringResource(R.string.sensevoice_models_ready)
        download is StreamingSpeechDownload.Cancelled -> stringResource(R.string.sensevoice_models_cancelled)
        download is StreamingSpeechDownload.Failed -> stringResource(R.string.sensevoice_models_failed)
        else -> stringResource(R.string.sensevoice_models_missing)
    }
    val name = stringResource(R.string.sensevoice_models_title)
    val hint = stringResource(R.string.sensevoice_models_hint)
    val downloadLabel = stringResource(R.string.sensevoice_models_download)
    val canAct = size != null && visit != null && settled
    GroupedSection(header = name, footer = hint) {
        row { InfoRow(sizeLabel ?: name, status, tag = "sensevoice-models-status") }
        row { SettingsAction(downloadLabel, enabled = canAct) { if (canActNow()) confirm = ModelAction.Download } }
        if (progress != null) row {
            SettingsAction(stringResource(R.string.sensevoice_models_cancel), enabled = visit != null) {
                if (foreground()) assets.cancelSenseVoice()
            }
        }
        row {
            SettingsAction(stringResource(R.string.sensevoice_models_delete), enabled = canAct) {
                if (canActNow()) confirm = ModelAction.Delete
            }
        }
    }
    val action = confirm
    if (action != null && sizeLabel != null) {
        val removing = action == ModelAction.Delete
        AppDialog(
            title = stringResource(if (removing) R.string.sensevoice_models_delete_confirm else R.string.sensevoice_models_download_confirm),
            text = if (removing) stringResource(R.string.sensevoice_models_delete_hint) else "$sizeLabel\n$hint",
            confirmLabel = if (removing) stringResource(R.string.sensevoice_models_confirm_delete) else downloadLabel,
            confirmStyle = if (removing) AppButtonStyle.Destructive else AppButtonStyle.Filled,
            dismiss = { confirm = null },
            confirm = {
                if (confirm == action) {
                    confirm = null
                    if (canActNow()) {
                        deleteFailed = false
                        if (!removing) assets.downloadSenseVoice()
                        else {
                            deleting = true
                            scope.launch {
                                try {
                                    assets.deleteSenseVoice()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    deleteFailed = true
                                } finally {
                                    deleting = false
                                }
                            }
                        }
                    }
                }
            },
        )
    }
}
