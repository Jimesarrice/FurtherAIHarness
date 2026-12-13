package dev.aiharness.feature.workspace

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingScheduleEditorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `only schedule entry opens and small screen can review both explicit offsets and discard via scrim`() {
        val synthetic = SyntheticScheduleMeeting()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var schedule by mutableStateOf(MeetingScheduleUiState())
        val controller = synthetic.controller(scope) { schedule = it }
        var launchCount = 0
        val handoff = MeetingScheduleCalendarHandoff({ true }, { {} }) {
            launchCount++
            MeetingScheduleCalendarLaunchResult.NO_HANDLER
        }
        val actions = MeetingScheduleActions(open = controller::open, field = controller::edit, offset = controller::chooseOffset,
            review = controller::review, edit = controller::backToEdit, close = controller::requestClose,
            keep = controller::keepEditing, discard = controller::discard,
            openCalendar = controller::requestCalendarHandoff,
            confirmCalendar = { controller.confirmCalendarHandoff(it, handoff) },
            dismissCalendar = controller::dismissCalendarHandoff)
        try {
            compose.setContent {
                AiHarnessTheme {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f), LocalReducedMotion provides true) {
                        MeetingDetailContent(synthetic.meeting.id, MeetingDetailUiState(meeting = synthetic.meeting,
                            actions = synthetic.preview, meetingSchedule = schedule), {}, {}, scheduleActions = actions)
                    }
                }
            }
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(text(R.string.meeting_schedule_edit)))
            compose.onAllNodesWithText(text(R.string.meeting_schedule_edit)).assertCountEquals(1)
                .filterToOne(hasAnyAncestor(hasTestTag("meeting-action-1"))).performClick()
            sheetText(R.string.meeting_schedule_notice).performScrollTo().assertIsDisplayed()
            sheetText(R.string.meeting_schedule_calendar_open).assertDoesNotExist()
            compose.runOnIdle { assertEquals(MeetingScheduleForm(synthetic.schedule.title), schedule.editor?.form) }
            sheetText(R.string.meeting_schedule_review).performScrollTo().performClick()
            compose.onAllNodesWithText(text(R.string.meeting_schedule_required)).assertCountEquals(5)
            set("title", "Final review title")
            set("zone", "America/New_York")
            set("start_date", "2026-11-01")
            set("start_time", "01:45")
            set("end_date", "2026-11-01")
            set("end_time", "01:30")
            offset("start", "UTC-04:00").performScrollTo().assertIsDisplayed().performClick()
            offset("end", "UTC-05:00").performScrollTo().assertIsDisplayed().performClick()
            sheetText(R.string.meeting_actions_time, "next Monday").performScrollTo().assertIsDisplayed()
            inSheet(hasText(synthetic.meeting.transcript)).performScrollTo().assertIsDisplayed()
            sheetText(R.string.meeting_schedule_review).performScrollTo().performClick()
            sheetText(R.string.meeting_schedule_review_title).assertIsDisplayed()
            inSheet(hasText("Final review title")).performScrollTo().assertIsDisplayed()
            inSheet(hasText("America/New_York")).performScrollTo().assertIsDisplayed()
            sheetText(R.string.meeting_schedule_final_time, "2026-11-01 01:45", "UTC-04:00").performScrollTo().assertIsDisplayed()
            sheetText(R.string.meeting_schedule_final_time, "2026-11-01 01:30", "UTC-05:00").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("meeting-schedule-title").assertDoesNotExist()
            compose.onNodeWithText(text(R.string.meeting_todo_confirm_create)).assertDoesNotExist()
            sheetText(R.string.meeting_schedule_calendar_open).performScrollTo().performClick()
            compose.onNodeWithText(text(R.string.meeting_schedule_calendar_confirm_title)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.meeting_schedule_calendar_confirm_text)).assertExists()
            compose.onNodeWithTag("app-dialog-dismiss").performScrollTo().performClick()
            compose.runOnIdle { assertEquals(0, launchCount) }
            sheetText(R.string.meeting_schedule_calendar_open).performScrollTo().performClick()
            compose.onNodeWithTag("app-dialog-confirm").performScrollTo().performClick()
            sheetText(R.string.meeting_schedule_calendar_unavailable).performScrollTo().assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, launchCount) }
            sheetText(CoreR.string.common_cancel).performScrollTo().performClick()
            compose.onNodeWithText(text(R.string.meeting_schedule_discard_title)).assertIsDisplayed()
            compose.onNodeWithTag("app-dialog-dismiss").performClick()
            sheetText(R.string.meeting_schedule_review_title).performScrollTo().assertIsDisplayed()
            // The expanded sheet can cover the scrim on this viewport; invoke its real dismiss action.
            compose.onNodeWithTag("app-sheet-scrim").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText(text(R.string.meeting_schedule_discard_title)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.meeting_todo_discard)).performClick()
            compose.onNodeWithTag("meeting-schedule-editor").assertDoesNotExist()
            compose.runOnIdle { assertNull(schedule.editor) }
        } finally { scope.cancel() }
    }

    private fun text(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Application>().getString(id, *args)
    private fun inSheet(matcher: SemanticsMatcher) = compose.onNode(matcher and hasAnyAncestor(hasTestTag("meeting-schedule-editor")))
    private fun sheetText(id: Int, vararg args: Any) = inSheet(hasText(text(id, *args)))
    private fun set(field: String, value: String) =
        compose.onNodeWithTag("meeting-schedule-$field").performScrollTo().performTextReplacement(value)
    private fun offset(endpoint: String, label: String) =
        inSheet(hasText(label) and hasAnyAncestor(hasTestTag("meeting-schedule-$endpoint-offsets")))
}
