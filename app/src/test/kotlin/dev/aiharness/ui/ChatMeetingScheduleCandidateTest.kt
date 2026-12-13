package dev.aiharness.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionEvidence
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingScheduleDraft
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import dev.aiharness.feature.workspace.MeetingScheduleCalendarHandoff
import dev.aiharness.feature.workspace.MeetingScheduleCandidateReview
import dev.aiharness.feature.workspace.R as WorkspaceR
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatMeetingScheduleCandidateTest {
    @get:Rule val compose = createRobolectricComposeRule()

    @Test fun chatCandidateNeedsExplicitFieldsAndSeparateCalendarConfirmation() = verify(stale = false)

    @Test fun chatCalendarConfirmationRejectsChangedTranscript() = verify(stale = true)

    private fun verify(stale: Boolean) {
        var meeting = MeetingView("meeting-exact", "Review", "Review next Monday", "")
        val snapshot = MeetingTranscriptSnapshot.capture(meeting)
        val batch = MeetingActionCandidates(snapshot.source, listOf(MeetingActionCandidate(
            MeetingActionKind.SCHEDULE, "Review", null, "next Monday", emptyList(),
            listOf(MeetingActionEvidence(0, meeting.transcript.length, meeting.transcript)),
        )))
        val launched = mutableListOf<MeetingScheduleDraft.Validated>()
        val completions = mutableListOf<Boolean>()
        val shown = mutableStateOf(true)
        val handoff = MeetingScheduleCalendarHandoff({ shown.value }, { {} }) {
            launched += it
            null
        }
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    if (shown.value) MeetingScheduleCandidateReview(snapshot, batch, 0,
                        readExact = { id -> meeting.takeIf { it.id == id } }, handoff = handoff,
                        onFinished = { completions += it; shown.value = false })
                }
            }
        }
        sheetText(WorkspaceR.string.meeting_schedule_notice).performScrollTo().assertIsDisplayed()
        sheetText(WorkspaceR.string.meeting_schedule_calendar_open).assertDoesNotExist()
        sheetText(WorkspaceR.string.meeting_schedule_review).performScrollTo().performClick()
        sheetText(WorkspaceR.string.meeting_schedule_calendar_open).assertDoesNotExist()
        set("zone", "UTC")
        set("start_date", "2027-01-11")
        set("start_time", "09:00")
        set("end_date", "2027-01-11")
        set("end_time", "09:30")
        sheetText(WorkspaceR.string.meeting_schedule_review).performScrollTo().performClick()
        sheetText(WorkspaceR.string.meeting_schedule_calendar_open).performScrollTo().performClick()
        compose.runOnIdle {
            assertTrue(launched.isEmpty())
            assertTrue(completions.isEmpty())
            if (stale) meeting = meeting.copy(transcript = "Review next Friday")
        }
        compose.onNodeWithTag("app-dialog-confirm").performScrollTo().performClick()
        compose.onNodeWithTag("meeting-schedule-editor").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(!stale), completions)
            if (stale) assertTrue(launched.isEmpty())
            else {
                val draft = launched.single()
                assertEquals("Review", draft.title)
                assertEquals(Instant.parse("2027-01-11T09:00:00Z").toEpochMilli(), draft.startEpochMillis)
                assertEquals(Instant.parse("2027-01-11T09:30:00Z").toEpochMilli(), draft.endEpochMillis)
            }
        }
    }

    private fun sheetText(id: Int) = compose.onNode(
        hasText(ApplicationProvider.getApplicationContext<Application>().getString(id)) and
            hasAnyAncestor(hasTestTag("meeting-schedule-editor")),
    )

    private fun set(field: String, value: String) =
        compose.onNodeWithTag("meeting-schedule-$field").performScrollTo().performTextReplacement(value)
}
