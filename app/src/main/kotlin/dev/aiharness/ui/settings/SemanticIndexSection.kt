package dev.aiharness.ui.settings

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.InfoRow
import dev.aiharness.core.ui.components.NavRow
import dev.aiharness.device.AndroidHostTools
import dev.aiharness.device.SemanticFileIndex.BuildResult
import dev.aiharness.device.SpeechAssets
import dev.aiharness.device.StreamingSpeechDownload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun SemanticIndexSection(host: AndroidHostTools, assets: SpeechAssets, onNavigate: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val index = host.semanticIndex
    val build by index.status.collectAsState()
    val download by assets.semanticProgress.collectAsState()
    val ready = speechPackReady(assets, SpeechAssets.ModelPack.SEMANTIC)
    var bytes by remember { mutableLongStateOf(0) }
    var job by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<IndexMessage?>(null) }
    LaunchedEffect(download, job) {
        bytes = index.diskBytes()
    }
    val failed = stringResource(R.string.semantic_failed)
    val cleared = stringResource(R.string.semantic_cleared)
    val active = download as? StreamingSpeechDownload.Downloading
    val modelState = when {
        active != null -> stringResource(R.string.semantic_progress, active.filesDone, active.filesTotal)
        ready -> stringResource(R.string.semantic_ready)
        download is StreamingSpeechDownload.Failed -> failed
        else -> stringResource(R.string.semantic_not_ready)
    }
    val size = android.text.format.Formatter.formatFileSize(context, bytes)
    val messageText = when (val current = message) {
        null -> ""
        IndexMessage.Busy -> stringResource(R.string.semantic_busy)
        IndexMessage.ModelRequired -> stringResource(R.string.semantic_model_required)
        is IndexMessage.Indexed -> stringResource(R.string.semantic_indexed, current.chunks, current.scanned, current.total)
        IndexMessage.Failed -> failed
        IndexMessage.Cleared -> cleared
    }
    val progress = if (build.running) stringResource(R.string.semantic_progress, build.scanned, build.total)
        else if (messageText.isNotEmpty()) "$size · $messageText" else size
    GroupedSection(stringResource(R.string.semantic_title), stringResource(R.string.semantic_footer)) {
        row {
            InfoRow(title = stringResource(R.string.semantic_model), text = modelState,
                textIcon = { ModelReadinessIcon(ready && active == null) })
        }
        row { ModelDownloadLink(SpeechAssets.ModelPack.SEMANTIC.target, onNavigate, ready = ready) }
        row { InfoRow(title = stringResource(R.string.semantic_title), text = progress) }
        if (job != null) row { NavRow(title = stringResource(R.string.semantic_cancel), onClick = { job?.cancel() }) }
        else {
            if (ready) row { NavRow(title = stringResource(R.string.semantic_build), onClick = {
                job = scope.launch {
                    try {
                        message = when (val result = index.build(host.fs)) {
                            BuildResult.Busy -> IndexMessage.Busy
                            BuildResult.ModelRequired -> IndexMessage.ModelRequired
                            is BuildResult.Indexed -> IndexMessage.Indexed(result.chunks, result.scanned, result.total)
                        }
                    }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = IndexMessage.Failed }
                    finally { job = null }
                }
            }) }
            if (bytes > 0) row { NavRow(title = stringResource(R.string.semantic_clear), onClick = {
                job = scope.launch {
                    try { index.clear(); message = IndexMessage.Cleared }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = IndexMessage.Failed }
                    finally { job = null }
                }
            }) }
        }
    }
}

/** Build and clear results are stored as values and formatted during composition, never inside the coroutine. */
private sealed interface IndexMessage {
    data object Busy : IndexMessage
    data object ModelRequired : IndexMessage
    data class Indexed(val chunks: Int, val scanned: Int, val total: Int) : IndexMessage
    data object Failed : IndexMessage
    data object Cleared : IndexMessage
}
