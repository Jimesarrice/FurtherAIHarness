package dev.aiharness.feature.workspace

import dev.aiharness.core.workspace.MeetingScheduleDraft

/** Identity of a single displayed confirmation. Not a launch event or saved state. */
class MeetingScheduleCalendarConfirmation internal constructor(val review: MeetingScheduleDraft.Validated)

enum class MeetingScheduleCalendarLaunchResult { NO_HANDLER, FAILED }

/** The host checks its own navigation entry and foreground lifecycle, and owns Android launch. */
class MeetingScheduleCalendarHandoff(
    val isCurrentPage: () -> Boolean,
    val observeInactive: (onInactive: () -> Unit) -> (() -> Unit),
    // Called synchronously on Main. A null result does not imply that any event was saved.
    val launch: (MeetingScheduleDraft.Validated) -> MeetingScheduleCalendarLaunchResult?,
)
