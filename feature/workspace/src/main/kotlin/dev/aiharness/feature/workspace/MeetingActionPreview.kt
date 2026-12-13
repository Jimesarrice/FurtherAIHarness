package dev.aiharness.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.MeetingButton
import dev.aiharness.core.ui.icons.MeetingIcons
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.components.GroupedSection
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView

@Composable
internal fun MeetingActionsSection(
    state: MeetingActionPreviewState,
    meeting: MeetingView?,
    onPrepare: () -> Unit,
    onCancel: () -> Unit,
    todos: MeetingTodoUiState = MeetingTodoUiState(),
    todoActions: MeetingTodoActions = MeetingTodoActions(),
    schedules: MeetingScheduleUiState = MeetingScheduleUiState(),
    scheduleActions: MeetingScheduleActions = MeetingScheduleActions(),
    canExtract: Boolean = false,
    calendarOnly: Boolean = false,
) {
    GroupedSection(header = stringResource(if (calendarOnly) CoreR.string.s7_meeting_calendar else R.string.meeting_actions_title)) {
        row {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm)) {
                if (!calendarOnly) {
                    Text(stringResource(R.string.meeting_actions_notice), style = AppType.Footnote)
                    if (todos.hasUnknownWrites) Text(stringResource(R.string.meeting_todo_unknown), color = MaterialTheme.colorScheme.error)
                    if (todos.hasRetainedDraft) TextButton(onClick = todoActions.restore, enabled = !schedules.hasEditor) {
                        Text(stringResource(R.string.meeting_todo_restore_draft))
                    }
                    if (todos.opening) DetailProgress(stringResource(R.string.meeting_todo_checking_source))
                    if (schedules.sourceUnavailable && schedules.editor == null && state.phase == MeetingActionPhase.PREVIEW) {
                        Text(stringResource(R.string.meeting_schedule_source_changed), color = MaterialTheme.colorScheme.error)
                    }
                    todos.issue?.let { Text(stringResource(R.string.meeting_actions_source_changed), color = MaterialTheme.colorScheme.error) }
                    MeetingButton(stringResource(R.string.meeting_actions_extract), MeetingIcons.Checklist, onPrepare,
                        enabled = canExtract)
                } else if (schedules.opening) {
                    DetailProgress(stringResource(R.string.meeting_schedule_checking))
                }
                val canOpenEditor = todos.editor == null && !todos.opening && !schedules.hasEditor
                when (state.phase) {
                    MeetingActionPhase.PREPARING -> DetailProgress(stringResource(R.string.meeting_actions_preparing))
                    MeetingActionPhase.RUNNING -> DetailProgress(stringResource(R.string.meeting_actions_running))
                    MeetingActionPhase.CANCELLED -> Text(stringResource(R.string.meeting_actions_cancelled), style = AppType.Footnote)
                    MeetingActionPhase.FAILED -> Text(actionErrorText(state.error), color = MaterialTheme.colorScheme.error)
                    MeetingActionPhase.PREVIEW -> {
                        // Defense in depth: never render candidates against a different loaded transcript.
                        val matches = remember(meeting, state.result) {
                            meeting != null && runCatching {
                                requireNotNull(state.result).requireMatchingSnapshot(MeetingTranscriptSnapshot.capture(meeting))
                            }.isSuccess
                        }
                        if (!matches) Text(actionErrorText(MeetingActionError.SOURCE_CHANGED), color = MaterialTheme.colorScheme.error)
                        else {
                            val result = requireNotNull(state.result)
                            if (result.candidates.isEmpty()) Text(stringResource(R.string.meeting_actions_empty))
                            else if (!calendarOnly) {
                                val count = result.candidates.size
                                Text(pluralStringResource(R.plurals.s7_meeting_review_count, count, count),
                                    Modifier.semantics { heading() }, style = AppType.Headline)
                            }
                            result.candidates.forEachIndexed { index, candidate ->
                                if (calendarOnly != (candidate.kind == MeetingActionKind.SCHEDULE)) return@forEachIndexed
                                val id = MeetingScheduleCandidateId(state.batchId, result.source, index)
                                MeetingActionCandidatePreview(
                                    candidate, id, todos.submissions[index], canOpenEditor, !schedules.sourceUnavailable,
                                    onEditTodo = { todoActions.open(index) },
                                    onEditSchedule = { scheduleActions.open(id) },
                                )
                            }
                        }
                    }
                    else -> Unit
                }
                if (!calendarOnly && state.phase in setOf(MeetingActionPhase.PREPARING, MeetingActionPhase.RUNNING)) {
                    MeetingButton(stringResource(CoreR.string.common_cancel), AppIcons.Close, onCancel)
                }
            }
        }
    }
}

@Composable
private fun MeetingActionCandidatePreview(
    candidate: MeetingActionCandidate,
    id: MeetingScheduleCandidateId,
    submission: MeetingTodoSubmission?,
    canOpen: Boolean,
    scheduleSourceAvailable: Boolean,
    onEditTodo: () -> Unit,
    onEditSchedule: () -> Unit,
) {
    var showEvidence by remember(id, candidate) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag("meeting-action-${id.index}"), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        Text(stringResource(if (candidate.kind == MeetingActionKind.TODO) R.string.meeting_actions_todo else R.string.meeting_actions_schedule),
            style = AppType.Footnote)
        Text(candidate.title, Modifier.semantics { heading() }, style = AppType.Headline)
        Text(stringResource(R.string.meeting_actions_assignee, candidate.assigneeText ?: stringResource(R.string.meeting_actions_missing)))
        Text(stringResource(R.string.meeting_actions_time, candidate.timeText ?: stringResource(R.string.meeting_actions_missing)))
        Text(stringResource(R.string.meeting_actions_uncertainties, candidate.uncertainties.takeIf { it.isNotEmpty() }?.joinToString("\n")
            ?: stringResource(R.string.meeting_actions_no_uncertainties)), style = AppType.Footnote)
        if (candidate.kind == MeetingActionKind.TODO) {
            when (submission?.status) {
                MeetingTodoStatus.CREATED -> Text(stringResource(R.string.meeting_todo_created))
                MeetingTodoStatus.UNKNOWN -> Text(stringResource(R.string.meeting_todo_unknown), color = MaterialTheme.colorScheme.error)
                MeetingTodoStatus.CHECKING, MeetingTodoStatus.CREATING -> Text(stringResource(R.string.meeting_todo_saving))
                MeetingTodoStatus.INVALID -> Text(stringResource(R.string.meeting_todo_expired))
                else -> MeetingButton(stringResource(R.string.meeting_todo_edit_create), MeetingIcons.Checklist, onEditTodo, enabled = canOpen)
            }
        } else if (candidate.kind == MeetingActionKind.SCHEDULE) {
            MeetingButton(stringResource(R.string.meeting_schedule_edit), MeetingIcons.Calendar, onEditSchedule,
                enabled = canOpen && scheduleSourceAvailable)
        }
        TextButton(onClick = { showEvidence = !showEvidence }) {
            Text(stringResource(if (showEvidence) R.string.meeting_actions_hide_evidence else R.string.meeting_actions_evidence))
        }
        if (showEvidence) candidate.evidence.forEach { evidence ->
            Text(stringResource(R.string.meeting_actions_evidence_range, evidence.startUtf16, evidence.endUtf16), style = AppType.Footnote)
            Text(evidence.quote, style = AppType.Body)
        }
    }
}

@Composable
internal fun MeetingActionConfirmation(
    state: MeetingActionPreviewState,
    onConfirm: (MeetingActionConfirmationIdentity) -> Unit,
    onCancel: (MeetingActionConfirmationIdentity) -> Unit,
) {
    if (state.phase != MeetingActionPhase.CONFIRM) return
    val target = state.target ?: return
    val snapshot = state.snapshot ?: return
    val identity = state.confirmationIdentity ?: return
    key(identity) {
        MeetingActionConsentSheet(target, snapshot.source, meetingTitle = null,
            onConfirm = { onConfirm(identity) }, onCancel = { onCancel(identity) })
    }
}

@Composable
internal fun MeetingActionConsentSheet(
    target: MeetingActionTarget,
    source: dev.aiharness.core.workspace.MeetingActionSource,
    meetingTitle: String?,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    AppSheet(onDismissRequest = onCancel, title = stringResource(R.string.meeting_actions_confirm_title)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("meeting-action-consent"),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
            if (meetingTitle != null) Text(meetingTitle, style = AppType.Headline)
            Text(stringResource(R.string.meeting_actions_provider, target.providerName))
            Text(stringResource(R.string.meeting_actions_model, target.modelId))
            Text(stringResource(R.string.meeting_actions_endpoint, target.endpointHost))
            Text(stringResource(R.string.meeting_actions_source, source.meetingId, source.transcriptSha256))
            Text(stringResource(R.string.meeting_actions_disclosure))
            Text(stringResource(if (meetingTitle == null) R.string.meeting_actions_notice else R.string.meeting_actions_chat_notice),
                style = AppType.Footnote)
            TextButton(onClick = onConfirm, modifier = Modifier.fillMaxWidth().testTag("meeting-action-confirm")) {
                Text(stringResource(R.string.meeting_actions_confirm))
            }
            TextButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().testTag("meeting-action-cancel")) {
                Text(stringResource(CoreR.string.common_cancel))
            }
        }
    }
}

@Composable
internal fun actionErrorText(error: MeetingActionError?): String = stringResource(when (error) {
    MeetingActionError.TARGET_UNAVAILABLE -> R.string.meeting_actions_target_unavailable
    MeetingActionError.CONFIGURATION_CHANGED -> R.string.meeting_actions_config_changed
    MeetingActionError.SOURCE_CHANGED -> R.string.meeting_actions_source_changed
    MeetingActionError.TRANSCRIPT_EMPTY -> R.string.meetings_error_transcript
    else -> R.string.meeting_actions_failed
})
