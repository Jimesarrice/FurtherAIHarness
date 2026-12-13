package dev.aiharness.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppDialog
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.components.AppTextField
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens

internal data class MeetingTodoActions(
    val open: (Int) -> Unit = {},
    val title: (String) -> Unit = {},
    val note: (String) -> Unit = {},
    val review: () -> Unit = {},
    val create: (MeetingTodoReviewIdentity) -> Unit = {},
    val close: () -> Boolean = { true },
    val keep: () -> Unit = {},
    val discard: () -> Unit = {},
    val restore: () -> Unit = {},
    val edit: () -> Unit = {},
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MeetingTodoEditorSheet(editor: MeetingTodoEditor?, actions: MeetingTodoActions) {
    editor ?: return
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var imeVisible by remember { mutableStateOf(false) }
    AppSheet(
        onDismissRequest = { actions.close() },
        confirmDismiss = {
            if (editor.busy) false
            else if (imeVisible) { keyboard?.hide(); focus.clearFocus(); false }
            else actions.close()
        },
    ) {
        val ime = WindowInsets.isImeVisible
        SideEffect { imeVisible = ime }
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).testTag("meeting-todo-editor"),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd)) {
            Text(stringResource(if (editor.reviewing) R.string.meeting_todo_review_title else R.string.meeting_todo_edit_title), style = AppType.Title2)
            if (editor.reviewing) {
                Text(stringResource(R.string.meeting_todo_final_title, editor.finalDetails().title), style = AppType.Headline)
                Text(stringResource(R.string.meeting_todo_final_note, editor.note))
            } else {
                AppTextField(editor.title, actions.title, Modifier.fillMaxWidth().testTag("meeting-todo-title"),
                    enabled = !editor.busy && editor.status !in setOf(MeetingTodoStatus.UNKNOWN, MeetingTodoStatus.CREATED),
                    label = { Text(stringResource(R.string.meeting_todo_title)) })
                AppTextField(editor.note, actions.note, Modifier.fillMaxWidth().testTag("meeting-todo-note"),
                    enabled = !editor.busy && editor.status !in setOf(MeetingTodoStatus.UNKNOWN, MeetingTodoStatus.CREATED),
                    minLines = 2, label = { Text(stringResource(R.string.meeting_todo_note)) })
            }
            Text(stringResource(R.string.meeting_todo_deadline), style = AppType.Body)
            Text(stringResource(R.string.meeting_todo_defaults), style = AppType.Footnote)
            Text(stringResource(R.string.meeting_todo_source, editor.sourceRef), style = AppType.Footnote)
            Text(stringResource(R.string.meeting_actions_source, editor.id.source.meetingId, editor.id.source.transcriptSha256), style = AppType.Footnote)
            Text(stringResource(R.string.meeting_todo_original_title, editor.original.title), style = AppType.Headline)
            Text(stringResource(R.string.meeting_actions_assignee, editor.original.assigneeText ?: stringResource(R.string.meeting_actions_missing)))
            Text(stringResource(R.string.meeting_todo_owner_notice), style = AppType.Footnote)
            Text(stringResource(R.string.meeting_actions_time, editor.original.timeText ?: stringResource(R.string.meeting_actions_missing)))
            Text(stringResource(R.string.meeting_actions_uncertainties, editor.original.uncertainties.takeIf { it.isNotEmpty() }?.joinToString("\n")
                ?: stringResource(R.string.meeting_actions_no_uncertainties)), style = AppType.Footnote)
            Text(stringResource(R.string.meeting_todo_original_evidence), style = AppType.Headline)
            editor.original.evidence.forEach { evidence ->
                Text(stringResource(R.string.meeting_actions_evidence_range, evidence.startUtf16, evidence.endUtf16), style = AppType.Footnote)
                Text(evidence.quote)
            }
            editor.issue?.let { Text(stringResource(if (it == MeetingTodoIssue.SOURCE_CHANGED) R.string.meeting_actions_source_changed
                else R.string.meeting_todo_expired), color = MaterialTheme.colorScheme.error) }
            when (editor.status) {
                MeetingTodoStatus.CHECKING, MeetingTodoStatus.CREATING -> DetailProgress(stringResource(R.string.meeting_todo_saving))
                MeetingTodoStatus.CREATED -> Text(stringResource(R.string.meeting_todo_created))
                MeetingTodoStatus.UNKNOWN -> Text(stringResource(R.string.meeting_todo_unknown), color = MaterialTheme.colorScheme.error)
                else -> Unit
            }
            if (editor.reviewing) {
                val review = editor.reviewIdentity
                TextButton(onClick = { if (review != null) actions.create(review) }, enabled = editor.canCreate, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.meeting_todo_confirm_create))
                }
                TextButton(onClick = actions.edit, enabled = !editor.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.meeting_todo_back_to_edit))
                }
            } else {
                TextButton(onClick = actions.review, enabled = editor.canReview, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.meeting_todo_review))
                }
            }
            TextButton(onClick = { actions.close() }, enabled = !editor.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(CoreR.string.common_cancel))
            }
        }
    }
    if (editor.discardPending) AppDialog(
        title = stringResource(R.string.meeting_todo_discard_title),
        text = stringResource(R.string.meeting_todo_discard_text),
        confirm = actions.discard, dismiss = actions.keep,
        confirmLabel = stringResource(R.string.meeting_todo_discard),
    )
}
