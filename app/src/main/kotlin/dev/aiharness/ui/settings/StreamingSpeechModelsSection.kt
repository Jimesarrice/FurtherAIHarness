package dev.aiharness.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.AppButton
import dev.aiharness.core.ui.components.AppButtonStyle
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.StreamingSpeechDownload
import dev.aiharness.device.ZipformerSileroSizes
import java.text.NumberFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun StreamingSpeechModelsSection(assets: SpeechAssets) {
    StreamingSpeechModelsSection(
        sizes = remember(assets) { assets.zipformerSileroSizes() },
        running = assets.running,
        downloadState = assets.streamingDownload,
        checkReady = assets::zipformerSileroReady,
        startDownload = assets::downloadZipformerSilero,
        cancelDownload = assets::cancelZipformerSilero,
    )
}

private enum class Readiness { Checking, Missing, Ready, CheckFailed }

@Composable
internal fun StreamingSpeechModelsSection(
    sizes: ZipformerSileroSizes?,
    running: StateFlow<Boolean>,
    downloadState: StateFlow<StreamingSpeechDownload>,
    checkReady: suspend () -> Boolean,
    startDownload: () -> Unit,
    cancelDownload: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val busy by running.collectAsStateWithLifecycle()
    val download by downloadState.collectAsStateWithLifecycle()
    val active = download as? StreamingSpeechDownload.Downloading
    var resumeToken by remember(lifecycleOwner) { mutableStateOf<Any?>(null) }
    var confirming by remember(lifecycleOwner) { mutableStateOf(false) }
    LifecycleResumeEffect(lifecycleOwner, lifecycleOwner = lifecycleOwner) {
        resumeToken = Any()
        onPauseOrDispose {
            resumeToken = null
            confirming = false
        }
    }

    // Only entry/resume or a streaming attempt ending starts an IO check. Progress
    // updates share the same key while downloading, and legacy activity isn't a key.
    val visit = resumeToken
    val settledDownload = download.takeUnless { active != null }
    var readiness by remember(sizes, visit, settledDownload) { mutableStateOf(Readiness.Checking) }
    LaunchedEffect(sizes, visit, settledDownload) {
        if (sizes != null && visit != null && settledDownload != null) {
            readiness = try {
                if (checkReady()) Readiness.Ready else Readiness.Missing
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Readiness.CheckFailed
            }
        }
    }

    fun foreground() = visit != null && resumeToken === visit && lifecycleOwner.lifecycle.currentState == Lifecycle.State.RESUMED
    val canStart = sizes != null && visit != null && !busy && active == null && readiness == Readiness.Missing
    fun canStartNow() = canStart && foreground() && !running.value && downloadState.value === settledDownload

    val sizeLabel = sizes?.let {
        val locale = LocalConfiguration.current.locales[0]
        val whole = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 0 }
        val decimal = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }
        stringResource(R.string.settings_streaming_models_size,
            whole.format(it.totalBytes / 1_000_000.0), whole.format(it.zipformerBytes / 1_000_000.0),
            decimal.format(it.sileroBytes / 1_000_000.0))
    }
    val status = when {
        sizes == null -> stringResource(R.string.settings_streaming_models_unavailable)
        active != null -> stringResource(R.string.settings_streaming_models_downloading, active.filesDone, active.filesTotal)
        busy -> stringResource(R.string.settings_streaming_models_other_busy)
        readiness == Readiness.Checking -> stringResource(R.string.settings_streaming_models_checking)
        readiness == Readiness.Ready -> stringResource(R.string.settings_streaming_models_ready)
        readiness == Readiness.CheckFailed -> stringResource(R.string.settings_streaming_models_check_failed)
        download is StreamingSpeechDownload.Cancelled -> stringResource(R.string.settings_streaming_models_cancelled)
        download is StreamingSpeechDownload.Failed -> stringResource(R.string.settings_streaming_models_failed)
        download is StreamingSpeechDownload.Completed -> stringResource(R.string.settings_streaming_models_invalid)
        else -> stringResource(R.string.settings_streaming_models_missing)
    }
    val hint = stringResource(R.string.settings_streaming_models_hint)
    GroupedSection(header = stringResource(R.string.settings_streaming_models_title), footer = hint) {
        row { InfoRow(sizeLabel ?: "Zipformer + Silero", status, tag = "streaming-models-status") }
        row {
            SettingsAction(stringResource(R.string.settings_streaming_models_download), enabled = canStart) {
                if (canStartNow()) confirming = true
            }
        }
        if (active != null) {
            row {
                SettingsAction(stringResource(R.string.settings_streaming_models_cancel), enabled = visit != null) {
                    if (foreground()) cancelDownload()
                }
            }
        }
    }

    if (confirming && sizeLabel != null) {
        AppSheet(onDismissRequest = { confirming = false }) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
            ) {
                Text(stringResource(R.string.settings_streaming_models_confirm_title),
                    Modifier.semantics { heading() }, style = AppType.Title2)
                Text(sizeLabel, style = AppType.Body)
                Text(hint, style = AppType.Subhead)
                AppButton(
                    text = stringResource(R.string.settings_streaming_models_confirm),
                    onClick = {
                        if (confirming) {
                            confirming = false // Consume approval before the synchronous start call.
                            if (canStartNow()) startDownload()
                        }
                    },
                    style = AppButtonStyle.Filled,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = canStart,
                    tag = "streaming-models-confirm",
                )
                AppButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = { confirming = false },
                    style = AppButtonStyle.Plain,
                    modifier = Modifier.fillMaxWidth(),
                    tag = "streaming-models-dismiss",
                )
            }
        }
    }
}
