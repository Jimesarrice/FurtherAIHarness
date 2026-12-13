package dev.aiharness.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.DownloadCatalog
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.StreamingSpeechDownload
import dev.aiharness.device.DownloadState
import dev.aiharness.device.DownloadStatus
import dev.aiharness.device.SpeechAssets.ModelPack
import dev.aiharness.device.image.LocalImagePack
internal sealed class ModelDownloadRow(val id: String, @StringRes val group: Int) {
    class Header(group: Int) : ModelDownloadRow("header-$group", group)
    class Chat(val catalogId: String) : ModelDownloadRow(catalogId, R.string.s7_group_chat)
    class VisionProjector(id: String) : ModelDownloadRow(id, dev.aiharness.R.string.vision_projector_title)
    data object Qwen4 : ModelDownloadRow(QWEN4_DOWNLOAD_TARGET, R.string.s7_group_chat)
    class Speech(val pack: ModelPack, @StringRes val name: Int, group: Int) :
        ModelDownloadRow(pack.target, group)
    class Image(val pack: LocalImagePack, @StringRes val name: Int) :
        ModelDownloadRow(pack.target, R.string.s7_group_image)
}

internal val ModelPack.target get() = "speech-${name.lowercase()}"
internal val LocalImagePack.target get() = "image-${name.lowercase()}"
internal const val MODEL_DOWNLOADS_ROUTE = "model-downloads"
internal const val QWEN4_DOWNLOAD_TARGET = "qwen4-35b-mobiinfer"
internal fun modelDownloadsRoute(target: String) = "$MODEL_DOWNLOADS_ROUTE/$target"

@Composable
internal fun ModelDownloadLink(target: String, onNavigate: (String) -> Unit, name: String? = null, ready: Boolean = false) {
    val label = stringResource(if (ready) R.string.s7_ready else R.string.s7_download_model)
    NavRow(title = name ?: label, value = label.takeIf { name != null }, statusIcon = { ModelReadinessIcon(ready) }) {
        onNavigate(modelDownloadsRoute(target))
    }
}

@Composable
internal fun ModelReadinessIcon(ready: Boolean) {
    val colors = AppTheme.extendedColors
    Icon(
        imageVector = if (ready) AppIcons.Check else AppIcons.Warning,
        contentDescription = null, // The adjacent status text already announces readiness.
        modifier = Modifier.size(Tokens.iconSm),
        tint = if (ready) colors.success else colors.warning,
    )
}

@Composable
internal fun speechPackReady(assets: SpeechAssets, pack: ModelPack): Boolean {
    val revision by assets.storageChanges.collectAsStateWithLifecycle()
    val status by remember(assets, pack) { assets.packStatus(pack) }.collectAsStateWithLifecycle()
    val phase = when (status) {
        StreamingSpeechDownload.Idle -> "idle"
        is StreamingSpeechDownload.Downloading -> "downloading"
        is StreamingSpeechDownload.Completed -> "completed"
        is StreamingSpeechDownload.Cancelled -> "cancelled"
        is StreamingSpeechDownload.Failed -> "failed"
    }
    var ready by remember(assets, pack) { mutableStateOf(false) }
    LaunchedEffect(assets, pack, revision, phase) {
        ready = if (phase == "downloading") false else assets.packStorage()[pack]?.ready == true
    }
    return ready
}

internal fun modelDownloadRows(chatIds: List<String> = DownloadCatalog.entries.map { it.id }): List<ModelDownloadRow> =
    modelDownloadRows(chatIds, DownloadCatalog.visionProjectors.map { it.download.id })

internal fun modelDownloadRows(chatIds: List<String>, projectorIds: List<String>): List<ModelDownloadRow> {
    fun speech(pack: ModelPack, name: Int, group: Int = R.string.s7_group_speech) = ModelDownloadRow.Speech(pack, name, group)
    return (chatIds.map(ModelDownloadRow::Chat) + ModelDownloadRow.Qwen4 +
        projectorIds.map(ModelDownloadRow::VisionProjector) + listOf(
        speech(ModelPack.ASR, R.string.s7_model_asr),
        speech(ModelPack.SPEAKERS, R.string.s7_model_speakers),
        speech(ModelPack.STREAMING, R.string.s7_model_streaming),
        speech(ModelPack.SENSEVOICE, R.string.s7_model_sensevoice),
        speech(ModelPack.VAD, R.string.s7_model_vad),
        speech(ModelPack.TTS, R.string.s7_model_tts, R.string.s7_group_tts),
        speech(ModelPack.CUSTOM_TTS, R.string.s7_model_custom_tts, R.string.s7_group_tts),
        speech(ModelPack.OCR, R.string.s7_model_ocr, R.string.settings_ocr_title),
        speech(ModelPack.SEMANTIC, R.string.s7_model_semantic, R.string.semantic_title),
        ModelDownloadRow.Image(LocalImagePack.BASE, R.string.s7_model_image_base),
        ModelDownloadRow.Image(LocalImagePack.EDIT, R.string.s7_model_image_edit),
        ModelDownloadRow.Image(LocalImagePack.TURBO, R.string.s7_model_image_turbo),
    )).groupBy { it.group }.flatMap { (group, rows) -> listOf(ModelDownloadRow.Header(group)) + rows }
}

internal fun downloadTargetIndex(rows: List<ModelDownloadRow>, target: String?): Int? =
    rows.indexOfFirst { it !is ModelDownloadRow.Header && it.id == target }.takeIf { it >= 0 }

internal fun StreamingSpeechDownload.asDownloadState(id: String): DownloadState = when (this) {
    StreamingSpeechDownload.Idle -> DownloadState(id)
    is StreamingSpeechDownload.Downloading -> DownloadState(id,
        status = when {
            verifying -> DownloadStatus.VERIFYING
            bytesTotal > 0 -> DownloadStatus.DOWNLOADING
            else -> DownloadStatus.PREPARING
        }, downloadedBytes = bytesDone, totalBytes = bytesTotal, bytesPerSec = bytesPerSec)
    is StreamingSpeechDownload.Completed -> DownloadState(id, status = DownloadStatus.COMPLETED)
    is StreamingSpeechDownload.Cancelled -> DownloadState(id, status = DownloadStatus.CANCELLED)
    is StreamingSpeechDownload.Failed -> DownloadState(id, status = DownloadStatus.FAILED, message = message)
}

internal val DownloadState.active get() = status == DownloadStatus.PREPARING ||
    status == DownloadStatus.DOWNLOADING || status == DownloadStatus.VERIFYING

internal data class TransferProgress(val fraction: Float?, val percent: Int?, val secondsLeft: Long?)
internal fun DownloadState.transferProgress(): TransferProgress {
    if (totalBytes <= 0) return TransferProgress(null, null, null)
    val done = downloadedBytes.coerceIn(0, totalBytes)
    val fraction = done.toDouble() / totalBytes
    val remaining = totalBytes - done
    val seconds = bytesPerSec.takeIf { it > 0 }?.let { remaining / it + if (remaining % it != 0L) 1 else 0 }
    return TransferProgress(fraction.toFloat(), (fraction * 100).toInt(), seconds)
}
