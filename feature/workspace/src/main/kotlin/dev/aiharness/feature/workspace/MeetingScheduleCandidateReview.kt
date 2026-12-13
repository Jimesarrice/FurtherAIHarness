package dev.aiharness.feature.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView

/** Adapts a single already-reviewed chat candidate to the same detail-page editor and confirmation. */
@Composable
fun MeetingScheduleCandidateReview(
    snapshot: MeetingTranscriptSnapshot,
    batch: MeetingActionCandidates,
    index: Int,
    readExact: suspend (String) -> MeetingView?,
    handoff: MeetingScheduleCalendarHandoff,
    onFinished: (editorOpened: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(MeetingScheduleUiState()) }
    val controller = remember(scope, snapshot, batch, index) {
        MeetingScheduleController(snapshot.source.meetingId, readExact, scope) { state = it }
    }
    DisposableEffect(controller) {
        controller.attachPage()
        controller.onPreview(MeetingActionPreviewState(
            phase = MeetingActionPhase.PREVIEW, snapshot = snapshot, result = batch, batchId = 1,
        ))
        controller.open(MeetingScheduleCandidateId(1, snapshot.source, index))
        onDispose { controller.detachPage() }
    }
    LaunchedEffect(state.sourceUnavailable) { if (state.sourceUnavailable) onFinished(false) }
    MeetingScheduleEditorSheet(state.editor, MeetingScheduleActions(
        field = controller::edit,
        offset = controller::chooseOffset,
        review = controller::review,
        edit = controller::backToEdit,
        close = { controller.requestClose().also { if (it) onFinished(false) } },
        keep = controller::keepEditing,
        discard = { controller.discard(); onFinished(false) },
        openCalendar = controller::requestCalendarHandoff,
        dismissCalendar = { controller.dismissCalendarHandoff(it); onFinished(false) },
        confirmCalendar = { confirmation ->
            controller.confirmCalendarHandoff(confirmation, MeetingScheduleCalendarHandoff(
                handoff.isCurrentPage, handoff.observeInactive,
            ) { review -> handoff.launch(review).also { onFinished(it == null) } })
        },
    ))
}
