package dev.aiharness.feature.chat

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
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
import dev.aiharness.feature.chat.MeetingActionReviewCoordinator.State
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS-w320dp-h480dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingActionReviewSheetTest {
    private val compose = createComposeRule()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { RuntimeEnvironment.setFontScale(2f) }
    }).around(compose)

    private val quote = "Maybe Friday, if the kit arrives.\nSee [notes](https://example.invalid)."
    private val scheduleQuote = "If Noor is free, let's meet."
    private val transcript = "$quote\n$scheduleQuote"
    private val source = MeetingTranscriptSnapshot.capture(MeetingView("fixture", "Synthetic meeting", transcript, "")).source
    private val todo = MeetingActionCandidate(
        MeetingActionKind.TODO, "Check the kit", null, "Friday, if the kit arrives", emptyList(),
        listOf(MeetingActionEvidence(0, quote.length, quote)),
    )
    private val schedule = MeetingActionCandidate(
        MeetingActionKind.SCHEDULE, "Meet about the kit", "Noor, if available", null,
        listOf("Noor has not confirmed.", "The time is still open."),
        listOf(MeetingActionEvidence(transcript.indexOf(scheduleQuote), transcript.length, scheduleQuote)),
    )

    @Test
    fun narrowLargeTextShowsRepeatedProposalsAndOnlyRevealsLiteralEvidenceOnClick() {
        show { MeetingActionReviewSheet(ready(todo, todo, schedule), onDismissRequest = {}) }
        val heading = node(R.string.meeting_review_title).assertIsDisplayed()
        heading.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { getLayout ->
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(getLayout(layouts))
            assertEquals(2f, layouts.single().layoutInput.density.fontScale)
        }
        val bounds = compose.onNodeWithTag("app-sheet").getUnclippedBoundsInRoot()
        assertEquals(320.dp, bounds.right - bounds.left)
        node(R.string.meeting_review_notice).assertIsDisplayed()
        compose.onNode(hasScrollAction()).assertExists()
        val titles = compose.onAllNodesWithText(todo.title)
        titles.assertCountEquals(2)
        titles[0].performScrollTo().assertIsDisplayed()
        titles[1].performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(text(R.string.meeting_review_todo)).assertCountEquals(2)
        val unknown = text(R.string.meeting_review_unknown)
        compose.onAllNodesWithText(text(R.string.meeting_review_assignee, unknown)).assertCountEquals(2)
        compose.onAllNodesWithText(text(R.string.meeting_review_due, checkNotNull(todo.timeText))).assertCountEquals(2)
        compose.onAllNodesWithText(text(R.string.meeting_review_no_uncertainties)).assertCountEquals(2)
        node(R.string.meeting_review_schedule).performScrollTo().assertIsDisplayed()
        node(R.string.meeting_review_assignee, checkNotNull(schedule.assigneeText)).performScrollTo().assertIsDisplayed()
        node(R.string.meeting_review_time, unknown).performScrollTo().assertIsDisplayed()
        schedule.uncertainties.forEach { compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }

        val showQuotes = compose.onAllNodesWithText(text(R.string.meeting_review_show_quotes))
        val literal = compose.onNodeWithText(quote)
        literal.assertDoesNotExist()
        compose.onNodeWithText(scheduleQuote).assertDoesNotExist()
        showQuotes.assertCountEquals(3)
        assertOnlyReviewActions(clickCount = 5)
        showQuotes[0].performScrollTo().assertIsDisplayed().performClick()
        literal.performScrollTo().assertIsDisplayed().assert(!hasClickAction())
        showQuotes.assertCountEquals(2)
        assertOnlyReviewActions(clickCount = 5)
        node(R.string.meeting_review_hide_quotes).performScrollTo().performClick()
        literal.assertDoesNotExist()
        showQuotes.assertCountEquals(3)
    }

    @Test
    fun equalAndDifferentReadyReplacementsDiscardExpansionAndIdleDoesNotSaveIt() {
        val original = ready(todo)
        var state by mutableStateOf<State>(original, referentialEqualityPolicy())
        show { MeetingActionReviewSheet(state, onDismissRequest = {}) }
        val literal = compose.onNodeWithText(quote)
        val showQuotes = node(R.string.meeting_review_show_quotes)
        showQuotes.performScrollTo().performClick()
        literal.assertExists()
        compose.runOnIdle {
            val equalReplacement = original.copy()
            assertEquals(original, equalReplacement)
            assertNotSame(original, equalReplacement)
            state = equalReplacement
        }
        literal.assertDoesNotExist()
        showQuotes.performScrollTo().performClick()
        literal.assertExists()
        compose.runOnIdle { state = ready(schedule) }
        literal.assertDoesNotExist()
        compose.onNodeWithText(todo.title).assertDoesNotExist()
        val otherQuote = compose.onNodeWithText(scheduleQuote)
        otherQuote.assertDoesNotExist()
        val current = compose.runOnIdle { state }
        showQuotes.performScrollTo().performClick()
        otherQuote.assertExists()
        compose.runOnIdle { state = State.Idle }
        compose.onNodeWithTag("app-sheet").assertDoesNotExist()
        compose.runOnIdle { state = current }
        otherQuote.assertDoesNotExist()
        showQuotes.performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun idleLoadingUnavailableAndEmptyAreDistinctAndOfferNoWriteActions() {
        var state by mutableStateOf<State>(State.Idle)
        show { MeetingActionReviewSheet(state, onDismissRequest = {}) }
        compose.onNodeWithTag("app-sheet").assertDoesNotExist()
        compose.runOnIdle { state = State.Loading }
        compose.onNodeWithText("审阅会议行动项").assertIsDisplayed()
        compose.onNodeWithText("这些建议尚未确认，也未创建任何事项。").assertIsDisplayed()
        compose.onNodeWithText("正在准备会议行动项建议…").performScrollTo().assertIsDisplayed()
        node(R.string.meeting_review_unavailable).assertDoesNotExist()
        node(R.string.meeting_review_empty).assertDoesNotExist()
        assertOnlyReviewActions(clickCount = 2)

        compose.runOnIdle { state = State.Unavailable }
        compose.onNodeWithText("会议行动项建议暂不可用。").performScrollTo().assertIsDisplayed()
        node(R.string.meeting_review_loading).assertDoesNotExist()
        node(R.string.meeting_review_empty).assertDoesNotExist()
        assertOnlyReviewActions(clickCount = 2)

        compose.runOnIdle { state = ready() }
        compose.onNodeWithText("没有提出行动项。").performScrollTo().assertIsDisplayed()
        node(R.string.meeting_review_unavailable).assertDoesNotExist()
        node(R.string.meeting_review_loading).assertDoesNotExist()
        assertOnlyReviewActions(clickCount = 2)
    }

    @Test
    @Suppress("DEPRECATION")
    fun closeScrimAndBackDelegateExactlyOncePerPresentation() {
        var state by mutableStateOf<State>(State.Loading)
        var dismissals = 0
        // Delay removing the sheet to exercise duplicate events before its owner responds.
        show { MeetingActionReviewSheet(state, onDismissRequest = { dismissals++ }) }
        val sheet = compose.onNodeWithTag("app-sheet")
        val scrim = compose.onNodeWithTag("app-sheet-scrim")
        val close = node(CoreR.string.common_close)
        val actions = listOf(
            { close.assertIsDisplayed().performClick() },
            { scrim.performSemanticsAction(SemanticsActions.OnClick) },
            { compose.runOnIdle { ShadowDialog.getLatestDialog().onBackPressed() } },
        )
        actions.forEachIndexed { index, dismiss ->
            dismiss()
            sheet.performSemanticsAction(SemanticsActions.Dismiss)
            compose.runOnIdle {
                assertEquals(index + 1, dismissals)
                state = State.Idle
            }
            sheet.assertDoesNotExist()
            compose.runOnIdle { state = State.Loading }
        }
    }

    private fun assertOnlyReviewActions(clickCount: Int) {
        val allowed = hasTestTag("app-sheet-scrim") or hasText(text(CoreR.string.common_close)) or
            hasText(text(R.string.meeting_review_show_quotes)) or hasText(text(R.string.meeting_review_hide_quotes))
        compose.onAllNodes(hasClickAction()).assertCountEquals(clickCount)
        compose.onAllNodes(hasClickAction() and !allowed).assertCountEquals(0)
        compose.onAllNodes(hasSetTextAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)).assertCountEquals(0)
    }

    private fun ready(vararg candidates: MeetingActionCandidate) =
        State.Ready(MeetingActionCandidates(source, candidates.toList()))

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            AiHarnessTheme {
                CompositionLocalProvider(LocalReducedMotion provides true, content = content)
            }
        }
    }

    private fun node(id: Int, vararg args: Any) = compose.onNodeWithText(text(id, *args))
    private fun text(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Application>().getString(id, *args)
}
