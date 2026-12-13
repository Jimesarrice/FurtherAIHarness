package dev.aiharness.core.data.db

import androidx.room.ColumnInfo

/** Background automation reads only the title and whether local minutes are available. */
data class AutomationMeetingMetadata(val title: String, val hasMinutes: Boolean)

/** Metadata only; loading the picker does not load any transcript. */
data class MeetingReviewRow(val id: String, val title: String, @ColumnInfo(name = "created_at") val createdAt: Long)

data class MeetingReviewTranscript(val id: String, @ColumnInfo(name = "transcript_json") val raw: String)
