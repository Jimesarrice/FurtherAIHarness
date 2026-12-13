package dev.aiharness.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.aiharness.R
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.components.MeetingButton
import dev.aiharness.core.ui.icons.AppIcons
import dev.aiharness.core.ui.components.AppSheet
import dev.aiharness.core.ui.theme.AppTheme
import dev.aiharness.core.ui.theme.AppType
import dev.aiharness.device.MeetingRecordingForeground.Command
import dev.aiharness.ui.ChatMeetingDeferredPage.Feedback

@Composable
internal fun MeetingDeferredControls(
    page: ChatMeetingDeferredPage,
    eligible: Command?,
    registeredCount: Int?,
    alwaysShow: Boolean = false,
    showConfirmation: Boolean = true,
    cancelRegistered: () -> Unit,
) {
    val colors = AppTheme.extendedColors
    // Only the exact live receipt may render accepted registration, not a stale click result.
    val feedback = page.feedback?.takeUnless { it == Feedback.Registered }
    if (alwaysShow || eligible != null || registeredCount != null || feedback != null || page.stopping) {
        HorizontalDivider(color = colors.separator)
        Column(Modifier.fillMaxWidth()) {
            if (eligible != null && page.foreground && !page.stopping) {
                DeferredAction(R.string.meeting_deferred_prepare, "meeting-deferred-prepare") { page.prepare(eligible) }
            }
            else if (alwaysShow && registeredCount == null && !page.stopping) {
                DeferredAction(R.string.meeting_deferred_prepare, "meeting-deferred-prepare", enabled = false) {}
                Text(stringResource(CoreR.string.s7_meeting_deferred_unavailable), style = AppType.Footnote)
            }
            if (page.stopping) {
                Text(stringResource(R.string.meeting_deferred_stopping), color = colors.secondaryLabel, style = AppType.Footnote)
            }
            if (registeredCount != null) {
                Text(pluralStringResource(R.plurals.meeting_deferred_registered_scope, registeredCount, registeredCount),
                    color = colors.label, style = AppType.Footnote)
                DeferredAction(R.string.meeting_deferred_cancel_task, "meeting-deferred-cancel-task",
                    enabled = page.foreground && !page.cancelling, action = cancelRegistered)
            }
            if (feedback != null) {
                Text(stringResource(feedback.label),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (feedback == Feedback.Cancelled) colors.secondaryLabel else colors.destructive,
                    style = AppType.Footnote)
            }
        }
    }
    if (showConfirmation) MeetingDeferredConfirmation(page)
}

@Composable
internal fun MeetingDeferredConfirmation(page: ChatMeetingDeferredPage) {
    val colors = AppTheme.extendedColors
    page.prepared?.let { prepared -> key(prepared) {
        dev.aiharness.core.ui.components.ConfirmationHapticEffect(prepared)
        AppSheet(onDismissRequest = { page.dismiss(prepared) }) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.meeting_deferred_title), Modifier.semantics { heading() },
                    color = colors.label, style = AppType.Title2)
                Text(pluralStringResource(R.plurals.meeting_deferred_tail_scope, prepared.offer.count, prepared.offer.count),
                    color = colors.label, style = AppType.Body)
                Text(stringResource(R.string.meeting_deferred_condition), color = colors.label, style = AppType.Body)
                Text(stringResource(R.string.meeting_deferred_limits), color = colors.secondaryLabel, style = AppType.Footnote)
                if (page.arming) {
                    Text(stringResource(R.string.meeting_deferred_arming), color = colors.secondaryLabel, style = AppType.Footnote)
                }
                DeferredAction(R.string.meeting_deferred_confirm, "meeting-deferred-confirm", enabled = !page.arming) {
                    page.confirm(prepared)
                }
                DeferredAction(if (page.arming) R.string.meeting_deferred_close else R.string.meeting_deferred_dismiss,
                    "meeting-deferred-dismiss") { page.dismiss(prepared) }
            }
        }
    } }
}

@Composable
private fun DeferredAction(@StringRes label: Int, tag: String, enabled: Boolean = true, action: () -> Unit) {
    val icon = when (label) {
        R.string.meeting_deferred_confirm -> AppIcons.Check
        R.string.meeting_deferred_cancel_task, R.string.meeting_deferred_close, R.string.meeting_deferred_dismiss -> AppIcons.Close
        else -> AppIcons.Translate
    }
    MeetingButton(stringResource(label), icon, action, Modifier.testTag(tag), enabled = enabled)
}

private val Feedback.label: Int get() = when (this) {
    Feedback.NotStopped -> R.string.meeting_deferred_no_stop
    Feedback.StoppedWithoutOffer -> R.string.meeting_deferred_no_offer
    Feedback.StopUnconfirmed -> R.string.meeting_deferred_stop_unconfirmed
    Feedback.OfferExpired -> R.string.meeting_deferred_expired
    Feedback.Active -> R.string.meeting_deferred_active
    Feedback.DurableUnconfirmed -> R.string.meeting_deferred_state_unconfirmed
    Feedback.CancellationUnconfirmed -> R.string.meeting_deferred_stale_cancel_unconfirmed
    Feedback.UnknownRegistration -> R.string.meeting_deferred_unknown
    Feedback.NotArmed -> R.string.meeting_deferred_not_armed
    Feedback.ArmUnconfirmed -> R.string.meeting_deferred_arm_unconfirmed
    Feedback.RevokeUnconfirmed -> R.string.meeting_deferred_revoke_unconfirmed
    Feedback.RollbackCancelUnconfirmed -> R.string.meeting_deferred_stale_cancel_unconfirmed
    Feedback.Registered -> R.string.meeting_deferred_registered
    Feedback.Cancelled -> R.string.meeting_deferred_cancelled
    Feedback.CancelUnconfirmed -> R.string.meeting_deferred_cancel_unconfirmed
}
