package dev.aiharness.feature.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt

@Composable
internal fun rememberMeetingPlaybackPage(
    source: MeetingPlaybackSource?,
    meetingId: String,
    state: MeetingDetailUiState,
    isCurrent: (Any) -> Boolean,
): MeetingPlaybackPage? {
    val text = state.meeting?.takeIf { it.id == meetingId }?.transcript
    val revision = state.transcriptRevision
    var page by remember(source, meetingId, revision, text) { mutableStateOf<MeetingPlaybackPage?>(null) }
    LaunchedEffect(source, meetingId, revision, text) {
        if (source == null || text.isNullOrBlank() || !isCurrent(revision)) return@LaunchedEffect
        val opened = try {
            source.openPlayback(meetingId, text)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        try {
            coroutineContext.ensureActive()
            if (isCurrent(revision)) page = opened
        } finally {
            if (page !== opened) opened?.close()
        }
    }
    val displayed = page
    DisposableEffect(displayed) { onDispose { displayed?.close() } }
    return displayed
}

@Composable
internal fun PlaybackTimestamp(text: String, block: Int, active: Boolean, tag: String, play: (Int) -> Unit) {
    val description = stringResource(R.string.playback_timestamp, text)
    val onClickLabel = stringResource(R.string.playback_play)
    Text(
        text,
        modifier = Modifier.testTag(tag).clickable(role = Role.Button, onClickLabel = onClickLabel) { play(block) }
            .semantics { contentDescription = description; selected = active }
            .heightIn(min = Tokens.minTouchTarget)
            .padding(vertical = Tokens.spaceSm),
        color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary,
        style = AppType.Body,
        textDecoration = TextDecoration.Underline,
    )
}

@Composable
internal fun PlaybackMinutes(
    text: String, map: MeetingTimestampMap, available: Set<Int>, active: Int?, play: (Int) -> Unit,
) {
    val lines = remember(text, map) { text.lines().map { it to map.resolve(it) } }
    if (lines.none { (_, cite) -> cite != null && cite.block in available }) {
        Text(text, style = AppType.Body, color = AppTheme.extendedColors.label)
        return
    }
    Column {
        lines.forEachIndexed { index, (line, cite) ->
            if (cite == null || cite.block !in available) {
                Text(line, style = AppType.Body, color = AppTheme.extendedColors.label)
            } else {
                Column(playbackHighlight(cite.block == active)) {
                    Text(line.substring(0, cite.range.first), style = AppType.Body)
                    PlaybackTimestamp(line.substring(cite.range), cite.block, cite.block == active, "playback-minutes-$index", play)
                    line.substring(cite.range.last + 1).takeIf(String::isNotEmpty)?.let { Text(it, style = AppType.Body) }
                }
            }
        }
    }
}

@Composable
internal fun playbackHighlight(active: Boolean): Modifier =
    if (active) Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer) else Modifier

@Composable
internal fun PlaybackControls(page: MeetingPlaybackPage, state: MeetingPlaybackState) {
    if (state.closed || (!state.checking && state.block == null && state.problem == null)) return
    Column(Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceXs)) {
        val message = when (state.problem) {
            MeetingPlaybackProblem.INTEGRITY -> R.string.playback_integrity
            MeetingPlaybackProblem.MISSING -> R.string.playback_missing
            MeetingPlaybackProblem.RECORDING -> R.string.playback_recording
            MeetingPlaybackProblem.FOCUS -> R.string.playback_focus
            MeetingPlaybackProblem.OUTPUT -> R.string.playback_output
            MeetingPlaybackProblem.EXPIRED -> R.string.playback_expired
            null -> if (state.checking) R.string.playback_checking else null
        }
        if (message != null) Text(
            stringResource(message),
            Modifier.testTag("playback-status").semantics { liveRegion = LiveRegionMode.Polite },
            style = AppType.Footnote,
        )
        if (state.block == null || state.durationMs <= 0) return@Column
        var drag by remember(page, state.block) { mutableStateOf<Float?>(null) }
        val position = (drag ?: state.positionMs.toFloat()).coerceIn(0f, state.durationMs.toFloat())
        val label = stringResource(R.string.playback_seek)
        val progress = stringResource(R.string.playback_position, position / 1000f, state.durationMs / 1000f)
        Slider(
            value = position,
            onValueChange = { drag = it },
            onValueChangeFinished = {
                drag?.let { page.seek(it.roundToInt()) }
                drag = null
            },
            valueRange = 0f..state.durationMs.toFloat(),
            modifier = Modifier.fillMaxWidth().testTag("playback-seek").semantics {
                contentDescription = label
                stateDescription = progress
            },
        )
        Text(progress, style = AppType.Footnote)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            PlaybackButton("−10", stringResource(R.string.playback_rewind), "playback-rewind", Modifier.weight(1f)) { page.skip(-10_000) }
            val toggle = stringResource(if (state.playing) R.string.playback_pause else R.string.playback_play)
            PlaybackButton(toggle, toggle, "playback-toggle", Modifier.weight(1.6f), page::toggle)
            PlaybackButton("+10", stringResource(R.string.playback_forward), "playback-forward", Modifier.weight(1f)) { page.skip(10_000) }
        }
    }
}

@Composable
private fun PlaybackButton(text: String, label: String, tag: String, modifier: Modifier, action: () -> Unit) {
    TextButton(onClick = action, modifier = modifier.testTag(tag).semantics { contentDescription = label }) {
        Text(text)
    }
}
