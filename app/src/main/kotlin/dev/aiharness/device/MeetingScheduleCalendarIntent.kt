package dev.aiharness.device

import android.content.Intent
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import dev.aiharness.core.workspace.MeetingScheduleDraft

/**
 * Builds an unlaunched calendar editor intent. The values are neither consent nor a save result.
 * Events.EVENT_TIMEZONE is a provider column, not a documented ACTION_INSERT extra, so the
 * reviewed zone is not sent. An editor can display the supplied instants in its own time zone.
 */
internal fun buildMeetingScheduleCalendarIntent(review: MeetingScheduleDraft.Validated): Intent {
    // Validated can still be constructed directly; reject a missing title or unordered instants.
    require(review.title.isNotBlank()) { "Calendar event title must not be blank" }
    require(review.endEpochMillis > review.startEpochMillis) { "Calendar event must end after it starts" }

    return Intent(Intent.ACTION_INSERT, Events.CONTENT_URI)
        .putExtra(Events.TITLE, review.title)
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, review.startEpochMillis)
        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, review.endEpochMillis)
}
