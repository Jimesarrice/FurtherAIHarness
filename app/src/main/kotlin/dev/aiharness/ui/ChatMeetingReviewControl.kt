package dev.aiharness.ui

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import dev.aiharness.R
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.feature.chat.ParsedMeetingActionReviewSheet
import dev.aiharness.feature.workspace.ManualMeetingActionConsentSheet
import dev.aiharness.feature.workspace.ManualMeetingActionReview.State
import dev.aiharness.feature.workspace.manualMeetingActionErrorText
import java.util.Date

/** Host-level (not composer) and equally available in ordinary and meeting-bound chats. */
@Composable
internal fun ChatMeetingReviewControl(page: ChatMeetingReviewPage) {
    val activation = page.activation
    TextButton(
        onClick = { activation?.let(page::open) },
        enabled = activation != null,
        modifier = Modifier.padding(horizontal = Tokens.spaceMd).testTag("chat-meeting-review-open"),
    ) { Text(stringResource(R.string.chat_meeting_review_open), style = AppType.Callout) }

    val panel = page.panel ?: return
    key(panel) {
        val dismiss = { page.dismiss(panel) }
        when (panel) {
            is ChatMeetingReviewPage.Picker -> MeetingPicker(panel, { page.select(panel, it) }, dismiss)
            is ChatMeetingReviewPage.Attempt -> {
                val state by panel.review.state.collectAsState()
                key(state::class) {
                    when (val current = state) {
                        State.Idle -> Unit
                        State.Preparing -> ReviewStatus(stringResource(R.string.chat_meeting_review_preparing), false, dismiss)
                        State.Running -> ReviewStatus(stringResource(R.string.chat_meeting_review_running), false, dismiss)
                        is State.Failed -> ReviewStatus(manualMeetingActionErrorText(current.error), true, dismiss)
                        is State.Consent -> ManualMeetingActionConsentSheet(
                            current, panel.meeting.title, { panel.review.confirm(current) }, dismiss,
                        )
                        is State.Ready -> ParsedMeetingActionReviewSheet(current.proposals, dismiss)
                    }
                }
            }
        }
    }
}

@Composable
private fun MeetingPicker(picker: ChatMeetingReviewPage.Picker, select: (String) -> Unit, dismiss: () -> Unit) {
    val context = LocalContext.current
    AppSheet(onDismissRequest = dismiss, title = stringResource(R.string.chat_meeting_review_pick)) {
        Column(
            Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Tokens.spaceSm),
        ) {
            val rows = picker.rows
            when {
                picker.failed -> Text(stringResource(R.string.chat_meeting_review_list_error), color = MaterialTheme.colorScheme.error)
                rows == null -> Text(stringResource(R.string.chat_meeting_review_loading), style = AppType.Body)
                rows.isEmpty() -> Text(stringResource(R.string.chat_meeting_review_empty), style = AppType.Body)
                else -> {
                    Text(stringResource(R.string.chat_meeting_review_picker_notice), style = AppType.Body)
                    rows.forEachIndexed { index, row ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        val date = Date(row.createdAt)
                        Column(
                            Modifier.fillMaxWidth().heightIn(min = Tokens.minTouchTarget)
                                .clickable(role = Role.Button) { select(row.id) }
                                .padding(vertical = Tokens.spaceSm),
                        ) {
                            Text(row.title, style = AppType.Headline)
                            Text(stringResource(R.string.chat_meeting_review_date,
                                DateFormat.getMediumDateFormat(context).format(date), DateFormat.getTimeFormat(context).format(date)),
                                style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
                            Text(stringResource(R.string.chat_meeting_review_id, row.id),
                                style = AppType.Footnote, color = AppTheme.extendedColors.secondaryLabel)
                        }
                    }
                }
            }
        }
        TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.Start)) {
            Text(stringResource(CoreR.string.common_cancel), style = AppType.Callout)
        }
    }
}

@Composable
private fun ReviewStatus(message: String, error: Boolean, dismiss: () -> Unit) {
    AppSheet(onDismissRequest = dismiss, title = stringResource(R.string.chat_meeting_review_open)) {
        Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(message, style = AppType.Body, color = if (error) MaterialTheme.colorScheme.error else AppTheme.extendedColors.label)
        }
        TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.Start)) {
            Text(stringResource(if (error) CoreR.string.common_close else CoreR.string.common_cancel), style = AppType.Callout)
        }
    }
}
