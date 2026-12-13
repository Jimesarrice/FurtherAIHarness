package dev.aiharness.feature.workspace

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.aiharness.core.ui.R as CoreR
import dev.aiharness.core.ui.theme.AiHarnessTheme
import dev.aiharness.core.ui.theme.LocalReducedMotion
import dev.aiharness.core.workspace.MeetingActionCandidate
import dev.aiharness.core.workspace.MeetingActionCandidates
import dev.aiharness.core.workspace.MeetingActionEvidence
import dev.aiharness.core.workspace.MeetingActionKind
import dev.aiharness.core.workspace.MeetingTranscriptSnapshot
import dev.aiharness.core.workspace.MeetingView
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingTodoEditorTest {
    @get:Rule val compose = createComposeRule()
    private val meeting = MeetingView("synthetic-meeting", "Synthetic meeting", "Plan on Friday.", "Original minutes")
    private val snapshot = MeetingTranscriptSnapshot.capture(meeting)
    private val candidate = MeetingActionCandidate(MeetingActionKind.TODO, "Original proposed title", "Other speaker", "Friday",
        listOf("Owner needs confirmation"), listOf(MeetingActionEvidence(0, 4, "Plan")))
    private val draft = MeetingTodoEditor(MeetingTodoCandidateId(1L, snapshot.source, 0), candidate)

    @Test fun `narrow large text editor exposes final fields evidence dirty guard and blocks saving close`() {
        var editor by mutableStateOf<MeetingTodoEditor?>(draft)
        var creates = 0
        val actions = MeetingTodoActions(
            title = { editor = editor!!.copy(title = it, reviewing = false, reviewIdentity = null) },
            note = { editor = editor!!.copy(note = it, reviewing = false, reviewIdentity = null) },
            review = { editor = editor!!.copy(reviewing = true, reviewIdentity = MeetingTodoReviewIdentity()) },
            create = { creates++; editor = editor!!.copy(status = MeetingTodoStatus.CREATING, reviewIdentity = null) },
            close = {
                when {
                    editor!!.busy -> false
                    editor!!.dirty -> { editor = editor!!.copy(discardPending = true); false }
                    else -> { editor = null; true }
                }
            },
            keep = { editor = editor!!.copy(discardPending = false) },
            discard = { editor = null },
            edit = { editor = editor!!.copy(reviewing = false, reviewIdentity = null) },
        )
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f), LocalReducedMotion provides true) {
                    MeetingTodoEditorSheet(editor, actions)
                }
            }
        }
        compose.onNodeWithTag("meeting-todo-title").performScrollTo().performTextReplacement("Reviewed synthetic title")
        compose.onNodeWithTag("meeting-todo-note").performScrollTo().performTextReplacement("Friday; verify with speaker")
        node(R.string.meeting_todo_deadline).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.meeting_todo_source, draft.sourceRef)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.meeting_todo_original_title, candidate.title)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Plan").performScrollTo().assertIsDisplayed()
        node(R.string.meeting_todo_review).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.meeting_todo_final_title, "Reviewed synthetic title")).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(text(R.string.meeting_todo_final_note, "Friday; verify with speaker")).performScrollTo().assertIsDisplayed()
        node(R.string.meeting_todo_defaults).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, creates) }
        node(CoreR.string.common_cancel).performScrollTo().performClick()
        node(R.string.meeting_todo_discard_title).assertIsDisplayed()
        compose.onNodeWithTag("app-dialog-dismiss").performClick()
        compose.runOnIdle { assertEquals("Reviewed synthetic title", editor?.title) }
        node(R.string.meeting_todo_confirm_create).performScrollTo().performClick()
        node(R.string.meeting_todo_confirm_create).assertIsNotEnabled().performTouchInput { click() }
        node(CoreR.string.common_cancel).performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, creates); assertTrue(editor!!.busy) }
        compose.onNodeWithTag("app-sheet-scrim").performClick()
        compose.onNodeWithTag("meeting-todo-editor").assertExists()
        compose.runOnIdle { assertEquals(1, creates) }
    }

    @Test fun `only todo candidate has edit action and created or unknown candidate cannot create again`() {
        val result = MeetingActionCandidates(snapshot.source, listOf(candidate, candidate.copy(kind = MeetingActionKind.SCHEDULE, title = "Event proposal")))
        var state by mutableStateOf(MeetingDetailUiState(meeting = meeting, summary = meeting.summary,
            actions = MeetingActionPreviewState(MeetingActionPhase.PREVIEW, snapshot = snapshot, result = result, batchId = 1)))
        val opens = mutableListOf<Int>()
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                    MeetingDetailContent(meeting.id, state, {}, {}, todoActions = MeetingTodoActions(open = { opens += it }))
                }
            }
        }
        val body = compose.onNode(hasScrollAction())
        body.performScrollToNode(hasText(text(R.string.meeting_todo_edit_create)))
        compose.onAllNodesWithText(text(R.string.meeting_todo_edit_create)).assertCountEquals(1)
        node(R.string.meeting_todo_edit_create).performClick()
        compose.runOnIdle { assertEquals(listOf(0), opens); state = state.copy(meetingTodos = MeetingTodoUiState(
            batch = 1, submissions = mapOf(0 to MeetingTodoSubmission(MeetingTodoStatus.CREATED)))) }
        body.performScrollToNode(hasText(text(R.string.meeting_todo_created)))
        node(R.string.meeting_todo_created).assertIsDisplayed()
        node(R.string.meeting_todo_edit_create).assertDoesNotExist()
        compose.runOnIdle { state = state.copy(meetingTodos = MeetingTodoUiState(batch = 1,
            submissions = mapOf(0 to MeetingTodoSubmission(MeetingTodoStatus.UNKNOWN)))) }
        body.performScrollToNode(hasText(text(R.string.meeting_todo_unknown)))
        node(R.string.meeting_todo_unknown).assertIsDisplayed()
        node(R.string.meeting_todo_edit_create).assertDoesNotExist()
    }

    @Test fun `final confirm forwards the exact identity of the rendered review`() {
        val first = MeetingTodoReviewIdentity()
        val second = MeetingTodoReviewIdentity()
        var editor by mutableStateOf(draft.copy(reviewing = true, reviewIdentity = first))
        val confirmed = mutableListOf<MeetingTodoReviewIdentity>()
        val actions = MeetingTodoActions(create = { confirmed += it })
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    MeetingTodoEditorSheet(editor, actions)
                }
            }
        }
        val confirm = node(R.string.meeting_todo_confirm_create)
        confirm.performScrollTo().performClick()
        compose.runOnIdle {
            assertSame(first, confirmed.single())
            editor = editor.copy(reviewIdentity = second)
        }
        confirm.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(2, confirmed.size)
            assertSame(second, confirmed.last())
        }
    }

    private fun text(id: Int, vararg args: Any): String = ApplicationProvider.getApplicationContext<Application>().getString(id, *args)
    private fun node(id: Int) = compose.onNodeWithText(text(id))
}
