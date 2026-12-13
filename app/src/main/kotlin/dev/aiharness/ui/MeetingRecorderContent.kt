package dev.aiharness.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.aiharness.R
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.MeetingButton
import dev.aiharness.core.ui.components.formatMeetingTime
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.icons.MeetingIcons
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.device.MEETING_SENSEVOICE_ASSETS
import dev.aiharness.device.MeetingCaptureMeter
import kotlinx.coroutines.launch

internal enum class MeetingRecordAction { START, PAUSE, RESUME }

internal data class MeetingRecorderButtons(
    val primary: MeetingRecordAction,
    val primaryReason: Int?,
    val canStop: Boolean,
    val canChangeRoute: Boolean,
    val showQueue: Boolean,
)

internal fun meetingRecorderButtons(
    status: String?, pending: Int, anotherMeetingActive: Boolean, routeReady: Boolean?, fast: Boolean,
): MeetingRecorderButtons {
    val active = status == "recording" || status == "paused"
    val draining = status == "draining"
    return MeetingRecorderButtons(
        primary = when (status) {
            "recording" -> MeetingRecordAction.PAUSE
            "paused" -> MeetingRecordAction.RESUME
            else -> MeetingRecordAction.START
        },
        primaryReason = when {
            status == "recording" -> null
            anotherMeetingActive -> CoreR.string.s7_meeting_other_active
            draining -> CoreR.string.s7_meeting_draining
            routeReady == null -> CoreR.string.s7_meeting_route_check
            !routeReady && fast -> CoreR.string.s7_meeting_model_missing
            !routeReady -> CoreR.string.s7_meeting_route_missing
            else -> null
        },
        canStop = active,
        canChangeRoute = !active && !draining && pending == 0,
        showQueue = !active && !draining && pending > 0,
    )
}

private fun recordingStatusLabel(status: String?): Int = when (status) {
    "recording" -> CoreR.string.s7_meeting_recording
    "paused" -> CoreR.string.s7_meeting_paused
    "draining" -> CoreR.string.s7_meeting_draining
    "failed" -> CoreR.string.s7_meeting_failed
    "interrupted" -> CoreR.string.s7_meeting_interrupted
    "error" -> CoreR.string.s7_meeting_start_error
    MEETING_SENSEVOICE_ASSETS -> R.string.sensevoice_assets_needed
    else -> CoreR.string.s7_meeting_stopped
}

@Composable
internal fun MeetingRecorderContent(
    modifier: Modifier, title: String, status: String?, pending: Int, savedOffset: Long,
    meter: @Composable () -> MeetingCaptureMeter?, transcript: String, buttons: MeetingRecorderButtons, error: String,
    useFast: Boolean, useLocal: Boolean, keepAudio: Boolean,
    onSelectRoute: (String) -> Unit, onToggleKeepAudio: () -> Unit,
    onOpenChat: () -> Unit, onOpenDetails: (() -> Unit)?, canOpenDetails: Boolean, onRename: ((String) -> Unit)?,
    onDownloadModels: (() -> Unit)?, onOpenPrivacy: (() -> Unit)?, onConfigureSpeech: (() -> Unit)?,
    onRetry: (() -> Unit)?, onDiscard: (() -> Unit)?, onPrimary: () -> Unit, onStop: () -> Unit,
    aboveRecorderControls: @Composable (() -> Unit)? = null,
    deferredControls: @Composable () -> Unit,
) {
    var settings by rememberSaveable { mutableStateOf(false) }
    var rename by rememberSaveable { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lines = remember(transcript) { transcript.takeLast(30_000).lineSequence().filter(String::isNotBlank).toList() }
    Column(modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = list, modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(Tokens.spaceLg),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
            ) {
                item("recorder-header") {
                    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                        Text(title.ifBlank { stringResource(CoreR.string.s7_meeting_title) },
                            Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                        CaptureHeader(meter, savedOffset, status, pending)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                            MeetingButton(stringResource(CoreR.string.s7_meeting_settings), AppIcons.Settings,
                                { settings = !settings }, selected = settings)
                            MeetingButton(stringResource(CoreR.string.s7_meeting_ask), AppIcons.Chat, onOpenChat)
                            if (onOpenDetails != null) MeetingButton(stringResource(CoreR.string.s7_meeting_details),
                                AppIcons.Folder, onOpenDetails, enabled = canOpenDetails)
                            if (onDownloadModels != null) MeetingButton(stringResource(CoreR.string.s7_model_downloads),
                                AppIcons.Settings, onDownloadModels)
                            if (onOpenPrivacy != null) MeetingButton(stringResource(CoreR.string.s7_privacy_title),
                                AppIcons.Settings, onOpenPrivacy)
                            if (onConfigureSpeech != null) MeetingButton(stringResource(CoreR.string.settings_p1_voice),
                                AppIcons.Settings, onConfigureSpeech)
                            if (onRename != null) MeetingButton(stringResource(CoreR.string.s7_meeting_rename), MeetingIcons.Rename,
                                { rename = title })
                        }
                        if (onOpenDetails != null && !canOpenDetails) Text(stringResource(
                            if (status in setOf("recording", "paused", "draining") || pending > 0) CoreR.string.s7_meeting_detail_wait
                            else CoreR.string.s7_meeting_no_transcript), style = MaterialTheme.typography.bodySmall)
                        if (settings) {
                            if (!buttons.canChangeRoute) Text(stringResource(CoreR.string.s7_meeting_transcription_locked),
                                style = MaterialTheme.typography.bodySmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                                FilterChip(!useFast && !useLocal, { onSelectRoute("cloud") },
                                    { Text(stringResource(CoreR.string.s7_meeting_cloud)) }, enabled = buttons.canChangeRoute)
                                FilterChip(!useFast && useLocal, { onSelectRoute("local") },
                                    { Text(stringResource(CoreR.string.s7_meeting_local)) }, enabled = buttons.canChangeRoute)
                                FilterChip(useFast, { onSelectRoute("fast") }, { Text(stringResource(R.string.sensevoice_meeting_choice)) },
                                    enabled = buttons.canChangeRoute, modifier = Modifier.testTag("meeting-sensevoice-route"))
                                FilterChip(keepAudio, onToggleKeepAudio, { Text(stringResource(CoreR.string.s7_meeting_keep_audio)) },
                                    enabled = buttons.canChangeRoute)
                            }
                        }
                        if (!useFast && !useLocal) Text(stringResource(CoreR.string.s7_meeting_cloud_hint),
                            style = MaterialTheme.typography.bodySmall)
                        if (buttons.showQueue) FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                            MeetingButton(stringResource(CoreR.string.s7_meeting_retry), AppIcons.Refresh, { onRetry?.invoke() }, enabled = onRetry != null)
                            MeetingButton(stringResource(CoreR.string.s7_meeting_discard), AppIcons.Delete, { onDiscard?.invoke() }, enabled = onDiscard != null)
                        }
                        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                        deferredControls()
                        HorizontalDivider()
                        Text(stringResource(CoreR.string.s7_meeting_live_text), Modifier.semantics { heading() },
                            style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(if (useFast) R.string.sensevoice_no_diarization else CoreR.string.s7_meeting_speakers),
                            style = MaterialTheme.typography.bodySmall)
                        if (lines.isEmpty()) Text(stringResource(CoreR.string.s7_meeting_live_empty))
                        else MeetingButton(stringResource(CoreR.string.s7_meeting_latest), AppIcons.ChevronDown,
                            { scope.launch { list.scrollToItem(lines.size) } })
                    }
                }
                items(lines) { line -> Text(line, style = MaterialTheme.typography.bodyLarge) }
            }
            aboveRecorderControls?.let { content ->
                Box(Modifier.align(Alignment.BottomEnd).padding(end = Tokens.spaceLg, bottom = Tokens.spaceSm)) { content() }
            }
        }
        Surface(tonalElevation = 3.dp) {
            Column(Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm)) {
                buttons.primaryReason?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
                RecordingButtons(buttons, onPrimary, onStop)
            }
        }
    }
    rename?.let { value ->
        AlertDialog(onDismissRequest = { rename = null },
            title = { Text(stringResource(CoreR.string.s7_meeting_rename)) },
            text = { OutlinedTextField(value, { rename = it.take(120) }, singleLine = true) },
            confirmButton = { TextButton(enabled = value.isNotBlank(), onClick = {
                onRename?.invoke(value.trim()); rename = null
            }) { Text(stringResource(CoreR.string.common_save)) } },
            dismissButton = { TextButton(onClick = { rename = null }) { Text(stringResource(CoreR.string.common_cancel)) } },
        )
    }
}

@Composable
private fun CaptureHeader(readMeter: @Composable () -> MeetingCaptureMeter?, saved: Long, status: String?, pending: Int) {
    val meter = readMeter()
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(Tokens.spaceMd), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
            Text(formatMeetingTime(meter?.elapsedMs ?: saved), style = MaterialTheme.typography.displaySmall,
                fontFamily = FontFamily.Monospace)
            Text(stringResource(recordingStatusLabel(status)), style = MaterialTheme.typography.labelLarge)
            if (pending > 0) Text(stringResource(CoreR.string.s7_meeting_pending, pending), style = MaterialTheme.typography.bodySmall)
            if (status == "recording") {
                val label = stringResource(CoreR.string.s7_meeting_input_level)
                Text(label, style = MaterialTheme.typography.labelMedium)
                LinearProgressIndicator(progress = { meter?.level ?: 0f },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = label })
            }
        }
    }
}

@Composable
internal fun RecordingButtons(buttons: MeetingRecorderButtons, onPrimary: () -> Unit, onStop: () -> Unit) {
    val (label, icon) = when (buttons.primary) {
        MeetingRecordAction.START -> CoreR.string.s7_meeting_start to AppIcons.Mic
        MeetingRecordAction.PAUSE -> CoreR.string.s7_meeting_pause to MeetingIcons.Pause
        MeetingRecordAction.RESUME -> CoreR.string.s7_meeting_resume to MeetingIcons.Play
    }
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
        MeetingButton(stringResource(label), icon, onPrimary,
            Modifier.heightIn(min = 60.dp).testTag("meeting-record-primary"), enabled = buttons.primaryReason == null, primary = true)
        MeetingButton(stringResource(CoreR.string.s7_meeting_stop), MeetingIcons.Stop, onStop,
            Modifier.heightIn(min = 60.dp).testTag("meeting-record-stop"), enabled = buttons.canStop)
    }
}
