package dev.aiharness.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.workspace.MeetingActionLimits
import dev.aiharness.core.workspace.MeetingScheduleDraft
import dev.aiharness.core.workspace.MeetingScheduleDraft.Endpoint
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class MeetingScheduleActions(
    val open: (MeetingScheduleCandidateId) -> Unit = {},
    val field: (MeetingScheduleField, String) -> Unit = { _, _ -> },
    val offset: (Endpoint, ZoneOffset) -> Unit = { _, _ -> },
    val review: () -> Unit = {},
    val edit: () -> Unit = {},
    val close: () -> Boolean = { true },
    val keep: () -> Unit = {},
    val discard: () -> Unit = {},
    val openCalendar: ((MeetingScheduleEditor) -> Unit)? = null,
    val confirmCalendar: (MeetingScheduleCalendarConfirmation) -> Unit = {},
    val dismissCalendar: (MeetingScheduleCalendarConfirmation) -> Unit = {},
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MeetingScheduleEditorSheet(editor: MeetingScheduleEditor?, actions: MeetingScheduleActions) {
    editor ?: return
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var imeVisible by remember(editor.id) { mutableStateOf(false) }
    AppSheet(
        onDismissRequest = { actions.close() },
        confirmDismiss = {
            when {
                editor.busy -> false
                imeVisible -> { keyboard?.hide(); focus.clearFocus(); false }
                else -> actions.close()
            }
        },
    ) {
        val ime = WindowInsets.isImeVisible
        SideEffect { imeVisible = ime }
        val scrollState = rememberScrollState()
        val review = editor.review
        val scrollToField = remember { MeetingScheduleField.entries.associateWith { BringIntoViewRequester() } }
        LaunchedEffect(review != null) { scrollState.scrollTo(0) }
        LaunchedEffect(editor.failedReviews) {
            if (editor.failedReviews > 0 && review == null) {
                MeetingScheduleField.entries.firstOrNull { it in editor.feedback.errors }
                    ?.let { scrollToField.getValue(it).bringIntoView() }
            }
        }
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(scrollState).testTag("meeting-schedule-editor"),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
        ) {
            Text(
                stringResource(if (review == null) R.string.meeting_schedule_edit else R.string.meeting_schedule_review_title),
                Modifier.semantics { heading() }, style = AppType.Title2,
            )
            Text(stringResource(R.string.meeting_schedule_notice), style = AppType.Footnote)
            if (editor.invalid) ScheduleError(stringResource(R.string.meeting_schedule_source_changed))

            if (review != null) {
                ScheduleReview(review)
            } else {
                ScheduleField(MeetingScheduleField.TITLE, R.string.meeting_schedule_title, editor.form.title, editor, actions, scrollToField)
                ScheduleHeading(R.string.meeting_schedule_manual)
                ScheduleField(MeetingScheduleField.ZONE, R.string.meeting_schedule_zone, editor.form.zone, editor, actions, scrollToField,
                    hint = R.string.meeting_schedule_zone_hint)
                ScheduleEndpoint(Endpoint.START, editor, actions, scrollToField)
                ScheduleEndpoint(Endpoint.END, editor, actions, scrollToField)
            }

            if (editor.busy || editor.checkingCalendar) DetailProgress(stringResource(R.string.meeting_schedule_checking))
            if (review != null) {
                editor.calendarFailure?.let {
                    ScheduleError(stringResource(when (it) {
                        MeetingScheduleCalendarLaunchResult.NO_HANDLER -> R.string.meeting_schedule_calendar_unavailable
                        MeetingScheduleCalendarLaunchResult.FAILED -> R.string.meeting_schedule_calendar_failed
                    }))
                }
                actions.openCalendar?.takeUnless { editor.invalid }?.let { open ->
                    TextButton(
                        onClick = { open(editor) },
                        enabled = !editor.busy && !editor.discardPending && !editor.checkingCalendar && editor.calendarConfirmation == null,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.meeting_schedule_calendar_open)) }
                }
                TextButton(onClick = actions.edit, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.meeting_todo_back_to_edit))
                }
            } else {
                TextButton(
                    onClick = { keyboard?.hide(); focus.clearFocus(); actions.review() },
                    enabled = !editor.busy && !editor.invalid && !editor.discardPending,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.meeting_schedule_review)) }
            }

            ScheduleHeading(R.string.meeting_schedule_evidence)
            Text(stringResource(R.string.meeting_actions_time, editor.draft.timeText ?: stringResource(R.string.meeting_actions_missing)))
            editor.draft.evidence.forEach { evidence ->
                Text(stringResource(R.string.meeting_actions_evidence_range, evidence.startUtf16, evidence.endUtf16), style = AppType.Footnote)
                Text(evidence.quote, style = AppType.Body)
            }
            TextButton(onClick = { actions.close() }, enabled = !editor.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(CoreR.string.common_cancel))
            }
        }
    }
    editor.calendarConfirmation?.let { confirmation ->
        AppDialog(
            title = stringResource(R.string.meeting_schedule_calendar_confirm_title),
            text = stringResource(R.string.meeting_schedule_calendar_confirm_text),
            confirm = { actions.confirmCalendar(confirmation) },
            dismiss = { actions.dismissCalendar(confirmation) },
            confirmLabel = stringResource(R.string.meeting_schedule_calendar_choose),
        )
    }
    if (editor.discardPending) AppDialog(
        title = stringResource(R.string.meeting_schedule_discard_title),
        text = stringResource(R.string.meeting_schedule_discard_text),
        confirm = actions.discard,
        dismiss = actions.keep,
        confirmLabel = stringResource(R.string.meeting_todo_discard),
    )
}

@Composable
private fun ScheduleEndpoint(
    endpoint: Endpoint,
    editor: MeetingScheduleEditor,
    actions: MeetingScheduleActions,
    scrollToField: Map<MeetingScheduleField, BringIntoViewRequester>,
) {
    val start = endpoint == Endpoint.START
    val dateField = if (start) MeetingScheduleField.START_DATE else MeetingScheduleField.END_DATE
    val timeField = if (start) MeetingScheduleField.START_TIME else MeetingScheduleField.END_TIME
    ScheduleHeading(if (start) R.string.meeting_schedule_start else R.string.meeting_schedule_end)
    ScheduleField(dateField, R.string.meeting_schedule_date, if (start) editor.form.startDate else editor.form.endDate,
        editor, actions, scrollToField, hint = R.string.meeting_schedule_date_hint)
    ScheduleField(timeField, R.string.meeting_schedule_time, if (start) editor.form.startTime else editor.form.endTime,
        editor, actions, scrollToField, hint = R.string.meeting_schedule_time_hint)
    val choices = editor.feedback.offsets[endpoint].orEmpty()
    if (choices.isNotEmpty()) {
        val selected = if (start) editor.form.startOffset else editor.form.endOffset
        val enabled = !editor.busy && !editor.invalid && !editor.discardPending
        Column(Modifier.selectableGroup().testTag(if (start) "meeting-schedule-start-offsets" else "meeting-schedule-end-offsets")) {
            choices.forEach { offset ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = Tokens.minTouchTarget)
                        .selectable(selected = selected == offset, enabled = enabled, role = Role.RadioButton,
                            onClick = { actions.offset(endpoint, offset) }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
                ) {
                    RadioButton(selected = selected == offset, onClick = null, enabled = enabled)
                    Text(utcOffset(offset), style = AppType.Body)
                }
            }
        }
    }
}

@Composable
private fun ScheduleField(
    field: MeetingScheduleField,
    label: Int,
    value: String,
    editor: MeetingScheduleEditor,
    actions: MeetingScheduleActions,
    scrollToField: Map<MeetingScheduleField, BringIntoViewRequester>,
    hint: Int? = null,
) {
    val error = editor.feedback.errors[field]?.takeIf {
        editor.failedReviews > 0 || it == MeetingScheduleInputError.GAP || it == MeetingScheduleInputError.CHOOSE_OFFSET
    }
    Column(
        Modifier.fillMaxWidth().bringIntoViewRequester(scrollToField.getValue(field)),
        verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs),
    ) {
        AppTextField(
            value, { actions.field(field, it) },
            Modifier.fillMaxWidth().testTag("meeting-schedule-${field.name.lowercase(Locale.ROOT)}"),
            enabled = !editor.busy && !editor.invalid && !editor.discardPending,
            singleLine = true, label = { Text(stringResource(label)) }, isError = error != null,
        )
        if (hint != null && error == null) Text(stringResource(hint), style = AppType.Footnote)
        if (error != null) ScheduleError(scheduleErrorText(error))
    }
}

@Composable
private fun ScheduleReview(review: MeetingScheduleDraft.Validated) {
    ScheduleHeading(R.string.meeting_schedule_title)
    Text(review.title, style = AppType.Body)
    ScheduleHeading(R.string.meeting_schedule_zone)
    Text(review.zoneId.id, style = AppType.Body)
    val formatter = remember { DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT) }
    val start = Instant.ofEpochMilli(review.startEpochMillis).atZone(review.zoneId)
    val end = Instant.ofEpochMilli(review.endEpochMillis).atZone(review.zoneId)
    ScheduleHeading(R.string.meeting_schedule_start)
    Text(stringResource(R.string.meeting_schedule_final_time, start.format(formatter), utcOffset(start.offset)))
    ScheduleHeading(R.string.meeting_schedule_end)
    Text(stringResource(R.string.meeting_schedule_final_time, end.format(formatter), utcOffset(end.offset)))
}

private fun utcOffset(offset: ZoneOffset): String = "UTC" + if (offset == ZoneOffset.UTC) "+00:00" else offset.id

@Composable
private fun ScheduleHeading(id: Int) {
    Text(stringResource(id), Modifier.semantics { heading() }, style = AppType.Headline)
}

@Composable
private fun ScheduleError(message: String) {
    Text(message, style = AppType.Footnote, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun scheduleErrorText(error: MeetingScheduleInputError): String = when (error) {
    MeetingScheduleInputError.INVALID_TITLE -> stringResource(R.string.meeting_schedule_invalid_title, MeetingActionLimits.MAX_TITLE_LENGTH)
    else -> stringResource(when (error) {
        MeetingScheduleInputError.REQUIRED -> R.string.meeting_schedule_required
        MeetingScheduleInputError.INVALID_DATE -> R.string.meeting_schedule_invalid_date
        MeetingScheduleInputError.INVALID_TIME -> R.string.meeting_schedule_invalid_time
        MeetingScheduleInputError.INVALID_ZONE -> R.string.meeting_schedule_invalid_zone
        MeetingScheduleInputError.GAP -> R.string.meeting_schedule_gap
        MeetingScheduleInputError.CHOOSE_OFFSET -> R.string.meeting_schedule_choose_offset
        MeetingScheduleInputError.OUT_OF_RANGE -> R.string.meeting_schedule_range
        MeetingScheduleInputError.END_NOT_AFTER_START -> R.string.meeting_schedule_order
        MeetingScheduleInputError.INVALID_TITLE -> error("Handled above")
    })
}
