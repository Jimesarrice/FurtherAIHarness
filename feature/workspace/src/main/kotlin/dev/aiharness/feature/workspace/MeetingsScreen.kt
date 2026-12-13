package dev.aiharness.feature.workspace

import android.media.MediaPlayer
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppTextField as OutlinedTextField
import dev.aiharness.core.ui.components.GroupedList
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.components.MeetingButton
import dev.aiharness.core.ui.components.formatMeetingTime
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.icons.MeetingIcons
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.core.engine.ReadAloudCache
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MeetingsTab(
    onOpenMeeting: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: MeetingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var pendingDelete by remember { mutableStateOf<MeetingView?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { if (!state.creating) viewModel.refresh() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audioPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val payload = withContext(Dispatchers.IO) {
                runCatching {
                    val name = context.contentResolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                        ?: "audio.m4a"
                    val mime = context.contentResolver.getType(uri) ?: "audio/*"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    Triple(bytes, name, mime)
                }.getOrNull()
            }
            if (payload?.first != null) {
                viewModel.transcribe(payload.first!!, payload.second, payload.third)
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        state.error?.takeUnless { state.creating }?.let {
            Text(
                text = meetingErrorText(it),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Tokens.spaceLg, vertical = Tokens.spaceSm),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(Tokens.spaceLg),
            horizontalArrangement = Arrangement.End,
        ) {
            MeetingButton(stringResource(R.string.meetings_import), AppIcons.Plus, viewModel::startCreate, primary = true)
        }
        if (state.meetings.isEmpty()) {
            Text(
                text = stringResource(R.string.meetings_empty),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Tokens.spaceLg),
            )
        } else {
            WorkspaceList(modifier = Modifier.weight(1f)) {
                items(state.meetings, key = { it.id }) { meeting ->
                    MeetingCard(
                        meeting = meeting,
                        onOpen = { onOpenMeeting(meeting.id) },
                        onDelete = { pendingDelete = meeting },
                    )
                }
            }
        }
    }

    if (state.creating) {
        AlertDialog(
            containerColor = MaterialTheme.colorScheme.surface,
            onDismissRequest = viewModel::cancelCreate,
            title = { Text(stringResource(R.string.meetings_create_title)) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                ) {
                    OutlinedTextField(
                        value = state.newTitle,
                        onValueChange = viewModel::updateTitle,
                        label = { Text(stringResource(R.string.meetings_title_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                        MeetingButton(stringResource(R.string.meetings_import_audio), AppIcons.Mic,
                            { audioPicker.launch(arrayOf("audio/*")) }, enabled = !state.transcribing)
                        if (state.transcribing) {
                            CircularProgressIndicator(strokeWidth = 2.dp)
                            Text(
                                stringResource(R.string.meetings_transcribing),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    OutlinedTextField(
                        value = state.newTranscript,
                        onValueChange = viewModel::updateTranscript,
                        label = { Text(stringResource(R.string.meetings_transcript_hint)) },
                        minLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    state.error?.let { Text(meetingErrorText(it), color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.create(onOpenMeeting) }, enabled = !state.saving && !state.transcribing) {
                    Text(stringResource(R.string.meetings_create))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelCreate) {
                    Text(stringResource(CoreR.string.common_cancel))
                }
            },
        )
    }

    pendingDelete?.let { meeting ->
        MeetingDeleteConfirmation(meeting, onDismiss = { pendingDelete = null }) {
            viewModel.delete(meeting.id)
            pendingDelete = null
        }
    }
}

@Composable
private fun MeetingCard(meeting: MeetingView, onOpen: () -> Unit, onDelete: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(Tokens.spaceLg), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
            Text(meeting.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            if (meeting.createdAt > 0) Text(DateFormat.getDateTimeInstance().format(Date(meeting.createdAt)), style = AppType.Footnote)
            if (meeting.summary.isNotBlank()) Text(stringResource(R.string.meetings_has_summary), style = AppType.Footnote)
            Text(meeting.transcript.take(120), style = AppType.Body)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                MeetingButton(stringResource(CoreR.string.s7_meeting_open), AppIcons.Folder, onOpen)
                MeetingButton(stringResource(R.string.workspace_delete), AppIcons.Delete, onDelete)
            }
        }
    }
}

@Composable
fun MeetingDetailScreen(
    meetingId: String,
    modifier: Modifier = Modifier,
    viewModel: MeetingDetailViewModel = hiltViewModel(),
    calendarHandoff: MeetingScheduleCalendarHandoff? = null,
    transcriptSource: MeetingTranscriptSource? = null,
    durationMs: Long? = null,
    onAsk: (() -> Unit)? = null,
    onDeleted: (() -> Unit)? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val transcriptBlocks = rememberMeetingTranscriptBlocks(transcriptSource, meetingId, state) { revision ->
        viewModel.state.value.transcriptRevision === revision
    }
    val playbackPage = rememberMeetingPlaybackPage(transcriptSource as? MeetingPlaybackSource, meetingId, state) { revision ->
        viewModel.state.value.transcriptRevision === revision
    }
    DisposableEffect(meetingId, viewModel) {
        viewModel.attachActions()
        onDispose { viewModel.closeActions() }
    }
    DisposableEffect(viewModel, calendarHandoff) {
        val unregister = calendarHandoff?.observeInactive?.invoke(viewModel::cancelScheduleCalendarHandoff)
        onDispose {
            unregister?.invoke()
            viewModel.cancelScheduleCalendarHandoff()
        }
    }
    val context = LocalContext.current
    LaunchedEffect(meetingId, state.ttsAudio) {
        val bytes = state.ttsAudio ?: return@LaunchedEffect
        var file: ReadAloudCache.Lease? = null
        var player: MediaPlayer? = null
        try {
            val ext = if (bytes.size >= 4 && bytes.copyOfRange(0, 4).contentEquals("RIFF".toByteArray())) "wav" else "mp3"
            withContext(Dispatchers.IO) {
                file = ReadAloudCache(context.cacheDir).create(ReadAloudCache.Source.MEETING, ext, bytes)
            }
            kotlinx.coroutines.suspendCancellableCoroutine<Unit> { continuation ->
                val mp = MediaPlayer()
                player = mp
                mp.setOnPreparedListener { if (continuation.isActive) it.start() }
                mp.setOnCompletionListener {
                    if (continuation.isActive) continuation.resumeWith(Result.success(Unit))
                }
                mp.setOnErrorListener { _, _, _ ->
                    if (continuation.isActive) continuation.resumeWith(Result.failure(IllegalStateException("Audio playback failed")))
                    true
                }
                mp.setDataSource(requireNotNull(file).file.absolutePath)
                mp.prepareAsync()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            viewModel.reportTtsFailure()
        } finally {
            player?.release()
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { file?.close() }
            viewModel.clearTtsAudio(bytes)
        }
    }

    var confirmDelete by remember(meetingId) { mutableStateOf(false) }
    MeetingTransferActions(state.meeting) { export, share ->
        MeetingDetailContent(
            meetingId = meetingId,
            state = state,
            onGenerateSummary = viewModel::generateSummary,
            onSpeak = viewModel::speak,
            modifier = modifier,
            transcriptBlocks = transcriptBlocks,
            playbackPage = playbackPage,
            durationMs = durationMs,
            onAsk = onAsk,
            onExport = export,
            onShare = share,
            onDelete = onDeleted?.let { { confirmDelete = true } },
            onPrepareActions = viewModel::prepareActions,
            onConfirmActions = viewModel::confirmActions,
            onDismissActionConfirmation = viewModel::dismissActionConfirmation,
            onCancelActions = viewModel::cancelActions,
            todoActions = MeetingTodoActions(viewModel::editCandidateTodo, viewModel::editTodoTitle, viewModel::editTodoNote,
                viewModel::reviewCandidateTodo, viewModel::confirmCandidateTodo, viewModel::requestCloseTodoEditor,
                viewModel::keepTodoDraft, viewModel::discardTodoDraft, viewModel::restoreTodoDraft, viewModel::backToTodoEdit),
            scheduleActions = MeetingScheduleActions(
                open = viewModel::editCandidateSchedule,
                field = viewModel::editScheduleField,
                offset = viewModel::chooseScheduleOffset,
                review = viewModel::reviewCandidateSchedule,
                edit = viewModel::backToScheduleEdit,
                close = viewModel::requestCloseScheduleEditor,
                keep = viewModel::keepScheduleDraft,
                discard = viewModel::discardScheduleDraft,
                openCalendar = calendarHandoff?.let { handoff ->
                    { editor -> if (handoff.isCurrentPage()) viewModel.requestScheduleCalendarHandoff(editor) }
                },
                confirmCalendar = { confirmation ->
                    calendarHandoff?.let { viewModel.confirmScheduleCalendarHandoff(confirmation, it) }
                },
                dismissCalendar = viewModel::dismissScheduleCalendarHandoff,
            ),
        )
    }
    if (confirmDelete) MeetingDeleteConfirmation(state.meeting, onDismiss = { confirmDelete = false }) {
        confirmDelete = false
        viewModel.delete { onDeleted?.invoke() }
    }
}

@Composable
internal fun MeetingDetailContent(
    meetingId: String,
    state: MeetingDetailUiState,
    onGenerateSummary: () -> Unit,
    onSpeak: () -> Unit,
    modifier: Modifier = Modifier,
    onPrepareActions: () -> Unit = {},
    onConfirmActions: (MeetingActionConfirmationIdentity) -> Unit = {},
    onDismissActionConfirmation: (MeetingActionConfirmationIdentity) -> Unit = {},
    onCancelActions: () -> Unit = {},
    todoActions: MeetingTodoActions = MeetingTodoActions(),
    scheduleActions: MeetingScheduleActions = MeetingScheduleActions(),
    transcriptBlocks: List<String>? = null,
    playbackPage: MeetingPlaybackPage? = null,
    durationMs: Long? = null,
    onAsk: (() -> Unit)? = null,
    onExport: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val playback = if (playbackPage == null) MeetingPlaybackState(closed = true)
        else playbackPage.state.collectAsStateWithLifecycle().value
    val page = playbackPage?.takeUnless { playback.closed }
    val available = remember(page, playback.missingBlocks) { page?.playableBlocks.orEmpty() - playback.missingBlocks }
    val timestamps = remember(page) { page?.let { MeetingTimestampMap(it.blocks) } }
    val transcriptHeading = stringResource(R.string.meetings_transcript)
    val groups = remember(page) { page?.blocks?.indices?.step(2)?.chunked(24).orEmpty() }
    val scope = rememberCoroutineScope()
    val play: (Int) -> Unit = { index -> if (page != null) scope.launch { page.playBlock(index) } }
    val list = rememberLazyListState()
    val actions = state.availability()
    // Keep the first five section indices stable even as playback and extraction change.
    fun jump(index: Int) { scope.launch { list.scrollToItem(index) } }
    Column(modifier.fillMaxSize()) {
        GroupedList(Modifier.weight(1f).testTag("meeting-detail-body"), state = list) {
            item(key = "title") {
                Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                    Text(
                        text = state.meeting?.title ?: stringResource(CoreR.string.s7_meeting_details),
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    state.meeting?.createdAt?.takeIf { it > 0 }?.let { createdAt ->
                        Text(DateFormat.getDateTimeInstance().format(Date(createdAt)), style = AppType.Footnote)
                    }
                    durationMs?.takeIf { it > 0 }?.let {
                        Text(stringResource(CoreR.string.s7_meeting_duration, formatMeetingTime(it)), style = AppType.Footnote)
                    }
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
                        Column(Modifier.fillMaxWidth().padding(Tokens.spaceSm)) {
                            val first = available.minOrNull()
                            MeetingButton(stringResource(CoreR.string.s7_meeting_play_original), MeetingIcons.Play,
                                { first?.let(play) }, Modifier.testTag("meeting-play-original"),
                                enabled = first != null && !playback.checking && !state.deleting)
                            if (first == null && state.meeting != null) Text(stringResource(CoreR.string.s7_meeting_recording_unavailable),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            item(key = "functions") {
                MeetingDetailButtons(state,
                    onTranscript = { jump(5) }, onSummary = { jump(2) },
                    onActions = { jump(3) }, onCalendar = { jump(4) },
                    onAsk = onAsk, onExport = onExport, onShare = onShare, onDelete = onDelete)
                state.error?.let {
                    Text(
                        text = when (it) {
                            MeetingDetailError.LOAD_FAILED -> stringResource(R.string.meetings_error_load)
                            MeetingDetailError.TRANSCRIPT_EMPTY -> stringResource(R.string.meetings_error_transcript)
                            MeetingDetailError.SUMMARY_FAILED -> stringResource(R.string.meetings_error_summary)
                            MeetingDetailError.TTS_UNAVAILABLE -> stringResource(R.string.meetings_error_tts_unavailable)
                            MeetingDetailError.TTS_FAILED -> stringResource(R.string.meetings_error_tts)
                            MeetingDetailError.DELETE_FAILED -> stringResource(CoreR.string.s7_meeting_delete_failed)
                        },
                        style = AppType.Footnote,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            item(key = "minutes") {
                Column(verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
                    MeetingTextSection(
                        heading = stringResource(R.string.meetings_summary),
                        text = state.summary.ifBlank { stringResource(R.string.meetings_no_summary) },
                        timestamps = timestamps, available = available, active = playback.block, play = play,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                        MeetingButton(stringResource(R.string.meetings_generate_summary), AppIcons.Assistant, onGenerateSummary,
                            enabled = actions.canSummarize, primary = true)
                        MeetingButton(stringResource(R.string.meetings_read_summary), AppIcons.VolumeUp, onSpeak,
                            enabled = actions.canReadAloud)
                    }
                    if (state.generating) DetailProgress(stringResource(R.string.meetings_generating))
                    if (state.speaking) DetailProgress(stringResource(R.string.meetings_speaking))
                    if (!actions.hasTranscript && state.summary.isBlank()) Text(stringResource(CoreR.string.s7_meeting_no_transcript),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
            item(key = "meeting-actions") {
                MeetingActionsSection(
                    state.actions, state.meeting, onPrepareActions, onCancelActions,
                    state.meetingTodos, todoActions, state.meetingSchedule, scheduleActions,
                    canExtract = actions.canExtract,
                )
            }
            item(key = "meeting-calendar") {
                if (actions.canAddToCalendar) MeetingActionsSection(
                    state.actions, state.meeting, onPrepareActions, onCancelActions,
                    state.meetingTodos, todoActions, state.meetingSchedule, scheduleActions, calendarOnly = true,
                )
            }
            if (page == null || available.isEmpty()) {
                item(key = "transcript") {
                    MeetingTranscriptSection(transcriptHeading, state.meeting?.transcript.orEmpty(), transcriptBlocks)
                }
            } else {
                items(groups.size, key = { "playback-transcript-$it" }) { group ->
                    PlaybackTranscriptGroup(transcriptHeading.takeIf { group == 0 }, page.blocks, groups[group], available, playback.block, play)
                }
            }
        }
        if (page != null) Surface(tonalElevation = 3.dp) { PlaybackControls(page, playback) }
    }
    MeetingActionConfirmation(state.actions, onConfirmActions, onDismissActionConfirmation)
    MeetingTodoEditorSheet(state.meetingTodos.editor, todoActions)
    MeetingScheduleEditorSheet(state.meetingSchedule.editor, scheduleActions)
}

@Composable
private fun MeetingTextSection(
    heading: String, text: String, timestamps: MeetingTimestampMap?, available: Set<Int>, active: Int?, play: (Int) -> Unit,
) {
    GroupedSection(header = heading) {
        row {
            Column(Modifier.fillMaxWidth().padding(Tokens.spaceLg)) {
                if (timestamps != null && available.isNotEmpty()) PlaybackMinutes(text, timestamps, available, active, play)
                else Text(text, style = AppType.Body, color = AppTheme.extendedColors.label)
            }
        }
    }
}

@Composable
private fun meetingErrorText(error: MeetingError): String = stringResource(
    when (error) {
        MeetingError.TITLE_REQUIRED -> R.string.meetings_error_title
        MeetingError.TRANSCRIPT_REQUIRED -> R.string.meetings_error_transcript
        MeetingError.LOAD_FAILED -> R.string.meetings_error_load
        MeetingError.SAVE_FAILED -> R.string.meetings_error_save
        MeetingError.AUDIO_PRIVACY_BLOCKED -> dev.aiharness.core.ui.R.string.s7_privacy_meeting_blocked
        MeetingError.AUDIO_UNAVAILABLE -> R.string.meetings_error_audio_unavailable
        MeetingError.AUDIO_FAILED -> R.string.meetings_error_audio
    }
)
