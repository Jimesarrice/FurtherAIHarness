package dev.aiharness.feature.chat

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.core.ui.theme.Tokens
import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.feature.chat.MeetingActionReviewCoordinator.State

/** Render the current, already authorized and parsed batch. The host owns its lifetime. */
@Composable
fun ParsedMeetingActionReviewSheet(
    proposals: dev.aiharness.core.workspace.MeetingActionCandidates,
    onDismissRequest: () -> Unit,
) {
    val ready = remember(proposals) { State.Ready(proposals) }
    MeetingActionReviewSheet(ready, onDismissRequest)
}

/** Display only. The owner handles dismissal and removes the sheet by returning to Idle. */
@Composable
@NonSkippableComposable // Compose must observe even a structurally equal Ready replacement.
internal fun MeetingActionReviewSheet(state: State, onDismissRequest: () -> Unit) {
    if (state == State.Idle) return

    var dismissalRequested by remember { mutableStateOf(false) }
    val dismiss = {
        if (!dismissalRequested) {
            dismissalRequested = true
            onDismissRequest()
        }
    }
    AppSheet(onDismissRequest = dismiss, title = stringResource(R.string.meeting_review_title)) {
        val ready = state as? State.Ready
        key(ready?.let(::ReadyIdentity)) {
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(remember { ScrollState(0) }),
                verticalArrangement = Arrangement.spacedBy(Tokens.spaceMd),
            ) {
                Text(stringResource(R.string.meeting_review_notice), style = AppType.Body)
                when (state) {
                    State.Idle -> Unit
                    State.Loading -> Text(stringResource(R.string.meeting_review_loading), style = AppType.Body)
                    State.Unavailable -> Text(
                        stringResource(R.string.meeting_review_unavailable),
                        color = MaterialTheme.colorScheme.error,
                        style = AppType.Body,
                    )
                    is State.Ready -> {
                        val candidates = state.proposals.candidates
                        if (candidates.isEmpty()) {
                            Text(stringResource(R.string.meeting_review_empty), style = AppType.Body)
                        }
                        candidates.forEachIndexed { index, candidate ->
                            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Proposal(candidate)
                        }
                    }
                }
            }
        }
        TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(CoreR.string.common_close), style = AppType.Callout)
        }
    }
}

// Ready is a data class; identical content from a different instance must start collapsed.
private class ReadyIdentity(private val state: State.Ready) {
    override fun equals(other: Any?): Boolean = other is ReadyIdentity && state === other.state
    override fun hashCode(): Int = System.identityHashCode(state)
}

@Composable
private fun Proposal(candidate: MeetingActionCandidate) {
    var expanded by remember { mutableStateOf(false) }
    val secondary = AppTheme.extendedColors.secondaryLabel
    val isTodo = candidate.kind == MeetingActionKind.TODO
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Tokens.spaceXs)) {
        Text(candidate.title, Modifier.semantics { heading() }, style = AppType.Headline)
        Text(
            stringResource(if (isTodo) R.string.meeting_review_todo else R.string.meeting_review_schedule),
            color = secondary,
            style = AppType.Footnote,
        )
        val unknown = stringResource(R.string.meeting_review_unknown)
        Text(stringResource(R.string.meeting_review_assignee, candidate.assigneeText ?: unknown), style = AppType.Body)
        Text(
            stringResource(
                if (isTodo) R.string.meeting_review_due else R.string.meeting_review_time,
                candidate.timeText ?: unknown,
            ),
            style = AppType.Body,
        )
        if (candidate.uncertainties.isEmpty()) {
            Text(stringResource(R.string.meeting_review_no_uncertainties), color = secondary, style = AppType.Footnote)
        } else {
            Text(stringResource(R.string.meeting_review_uncertainties), color = secondary, style = AppType.Footnote)
            candidate.uncertainties.forEach { Text(it, color = secondary, style = AppType.Footnote) }
        }
        TextButton(
            onClick = { expanded = !expanded },
            contentPadding = PaddingValues(end = Tokens.spaceMd),
        ) {
            Text(
                stringResource(if (expanded) R.string.meeting_review_hide_quotes else R.string.meeting_review_show_quotes),
                style = AppType.Footnote,
            )
        }
        if (expanded) candidate.evidence.forEach { Text(it.quote, color = secondary, style = AppType.Footnote) }
    }
}
